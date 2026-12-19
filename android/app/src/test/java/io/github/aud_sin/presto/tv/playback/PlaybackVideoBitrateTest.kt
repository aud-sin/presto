package io.github.aud_sin.presto.tv.playback

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class PlaybackVideoBitrateTest {
    private val scope = PlaybackEvidenceScope(1, null)

    @Test fun weightsUnequalRatesByExactMediaDurationAndReplacesOldestCompletion() {
        val bitrate = receiver()
        bitrate.add(1, 12_000_000, 4_000_000)
        assertNull(bitrate.value())
        bitrate.add(2, 12_000_000, 6_000_000)
        assertNull(bitrate.value())
        bitrate.add(3, 10_000_000, 5_000_000)
        assertEquals(18.133333333333, bitrate.value()!!.mbps, 1e-10)
        assertEquals("18.1", bitrate.value()!!.format(Locale.UK))
        bitrate.add(4, 2_000_000, 2_000_000)
        assertEquals("14.8", bitrate.value()!!.format(Locale.UK))
    }

    @Test fun duplicatesDoNotFillOrRefreshTheWindowAndOccurrenceWinsOverArrival() {
        val bitrate = receiver()
        bitrate.add(1, 12_000_000, 4_000_000, at = 101)
        bitrate.add(1, 12_000_000, 4_000_000, at = 105)
        bitrate.add(2, 12_000_000, 6_000_000, at = 102)
        assertNull(bitrate.value())
        bitrate.add(4, 2_000_000, 2_000_000, at = 104)
        bitrate.add(3, 10_000_000, 5_000_000, at = 103)
        assertEquals("14.8", bitrate.value()!!.format(Locale.UK))
        bitrate.add(4, 3_000_000, 2_000_000, at = 106)
        assertEquals("18.1", bitrate.value()!!.format(Locale.UK))
    }

    @Test fun excludesUnqualifiedRolesPartialRangeAndAmbiguousLineage() {
        val bitrate = receiver()
        bitrate.add(1, 12_000_000, 4_000_000)
        bitrate.add(2, 12_000_000, 6_000_000)
        for (role in PlaybackLoadRole.entries - PlaybackLoadRole.VIDEO) {
            bitrate.add(3, 10_000_000, 5_000_000, change = { it.copy(role = role) })
        }
        for (outcome in listOf(PlaybackLoadPhase.CANCELLED, PlaybackLoadPhase.FAILED)) {
            bitrate.add(3, 10_000_000, 5_000_000, change = { it.copy(outcome = outcome) })
        }
        bitrate.add(3, 10_000_000, 5_000_000, change = { it.copy(completeRange = null) })
        bitrate.add(3, 10_000_000, 5_000_000, change = { it.copy(completeRange = 100L..200L) })
        bitrate.add(3, 10_000_000, 0)
        bitrate.add(3, 10_000_000, 5_000_000, change = { it.copy(exchangeId = null) })
        bitrate.add(3, 10_000_000, 5_000_000, ambiguous = true)
        bitrate.add(3, 10_000_000, 5_000_000, qualifiedScope = PlaybackEvidenceScope(2, null))
        bitrate.add(3, 10_000_000, 5_000_000, composition = MediaTrackComposition.AUDIO)
        assertNull(bitrate.value())
        bitrate.add(3, 10_000_000, 5_000_000, rangeStart = 15_000_000)
        assertEquals("18.1", bitrate.value()!!.format(Locale.UK))
    }

    @Test fun separatesPrefetchAndAtoBtoAContextsAndRejectsLateEvidenceAfterSeal() {
        val bitrate = receiver()
        for (id in 1L..3) bitrate.add(id, 1_000_000, 4_000_000)
        assertEquals("2.0", bitrate.value()!!.format(Locale.UK))
        bitrate.add(4, 1_000_000, 4_000_000, at = 109, rendition = 2)
        bitrate.effectiveRendition(2, 110)
        bitrate.add(4, 1_000_000, 4_000_000, at = 109, rendition = 2)
        assertNull(bitrate.value())
        bitrate.effectiveRendition(1, 120)
        for (id in 1L..3) bitrate.add(id, 1_000_000, 4_000_000)
        assertNull(bitrate.value())
        bitrate.add(1, 1_000_000, 4_000_000, at = 121)
        bitrate.add(2, 1_000_000, 4_000_000, at = 122)
        bitrate.cutOff(124)
        bitrate.add(3, 1_000_000, 4_000_000, at = 125)
        assertNull(bitrate.value())
        bitrate.add(3, 1_000_000, 4_000_000, at = 123)
        assertEquals("2.0", bitrate.value()!!.format(Locale.UK))
        bitrate.seal()
        bitrate.add(5, 2_000_000, 4_000_000, at = 124)
        assertEquals("2.0", bitrate.value()!!.format(Locale.UK))
    }

    @Test fun aCompletionTieThatMakesLatestThreeAmbiguousIsInsufficient() {
        val bitrate = receiver()
        for (id in 1L..4) bitrate.add(id, 1_000_000 * id, 4_000_000, at = 105)
        assertNull(bitrate.value())
        for (id in 5L..7) bitrate.add(id, 1_000_000, 4_000_000, at = 110 + id)
        assertEquals("2.0", bitrate.value()!!.format(Locale.UK))
    }

    @Test fun distinctLogicalSequenceAndDiscontinuityRetainDistinctSamples() {
        val bitrate = receiver()
        bitrate.add(1, 12_000_000, 4_000_000, segment = LogicalMediaSegment(1, 8, 0))
        bitrate.add(2, 12_000_000, 6_000_000, segment = LogicalMediaSegment(1, 8, 1))
        bitrate.add(3, 10_000_000, 5_000_000, segment = LogicalMediaSegment(1, 9, 1))
        assertEquals("18.1", bitrate.value()!!.format(Locale.UK))
    }

    @Test fun conflictingEffectiveRenditionsAtTheSameOccurrenceInvalidateTheWindow() {
        val bitrate = receiver()
        for (id in 1L..3) bitrate.add(id, 1_000_000, 4_000_000)
        assertNotNull(bitrate.value())
        bitrate.effectiveRendition(2, 100)
        for (id in 1L..3) bitrate.add(id, 1_000_000, 4_000_000, rendition = 2)
        assertNull(bitrate.value())
    }

    @Test fun oneLoadCannotBecomeTwoLogicalSegments() {
        val bitrate = receiver()
        for (id in 1L..3) bitrate.add(id, 1_000_000, 4_000_000)
        assertNotNull(bitrate.value())
        bitrate.add(3, 1_000_000, 4_000_000, segment = LogicalMediaSegment(1, 9, 0))
        assertNull(bitrate.value())
    }

    @Test fun measurementBasisChangesRequireThreeNewDistinctCompletions() {
        val bitrate = receiver()
        for (id in 1L..3) bitrate.add(id, 1_000_000, 4_000_000)
        assertEquals(MediaBitrateBasis.VIDEO_SEGMENT_BODY, bitrate.value()?.basis)
        bitrate.add(4, 2_000_000, 4_000_000, composition = MediaTrackComposition.VIDEO_AUDIO)
        bitrate.add(4, 2_000_000, 4_000_000, at = 105, composition = MediaTrackComposition.VIDEO_AUDIO)
        bitrate.add(5, 3_000_000, 6_000_000, composition = MediaTrackComposition.VIDEO_AUDIO_TEXT)
        assertNull(bitrate.value())
        bitrate.add(6, 1_000_000, 2_000_000, composition = MediaTrackComposition.VIDEO_AUDIO)
        assertEquals(4.0, bitrate.value()!!.mbps, 1e-12)
        assertEquals(setOf(MediaTrackComposition.VIDEO_AUDIO, MediaTrackComposition.VIDEO_AUDIO_TEXT),
            bitrate.value()?.compositions)
        bitrate.add(7, 1_000_000, 4_000_000, composition = MediaTrackComposition.VIDEO_TEXT)
        bitrate.add(8, 1_000_000, 4_000_000)
        assertNull(bitrate.value())
        bitrate.add(9, 1_000_000, 4_000_000, composition = MediaTrackComposition.VIDEO_TEXT)
        assertEquals(setOf(MediaTrackComposition.VIDEO, MediaTrackComposition.VIDEO_TEXT), bitrate.value()?.compositions)
        bitrate.cutOff(106)
        assertEquals(MediaBitrateBasis.VIDEO_AUDIO_SEGMENT_BODY, bitrate.value()?.basis)
    }

    @Test fun conflictingCompositionForOneLogicalSegmentCannotQualifyIt() {
        val bitrate = receiver()
        for (id in 1L..3) bitrate.add(id, 1_000_000, 4_000_000)
        bitrate.add(3, 1_000_000, 4_000_000, composition = MediaTrackComposition.VIDEO_TEXT)
        assertNull(bitrate.value())
        bitrate.add(3, 1_000_000, 4_000_000)
        assertNull(bitrate.value())
    }

    private fun receiver() = PlaybackMediaBitrate(scope).also { it.effectiveRendition(1, 100) }

    private fun PlaybackMediaBitrate.add(
        id: Long,
        bytes: Long,
        duration: Long,
        at: Long = 100 + id,
        rendition: Long = 1,
        rangeStart: Long = 0,
        segment: LogicalMediaSegment = LogicalMediaSegment(1, id, 0),
        qualifiedScope: PlaybackEvidenceScope = scope,
        ambiguous: Boolean = false,
        composition: MediaTrackComposition = MediaTrackComposition.VIDEO,
        change: (PlaybackTransferObservation) -> PlaybackTransferObservation = { it },
    ) {
        val range = rangeStart until (rangeStart + bytes)
        val transfer = change(PlaybackTransferObservation(id, PlaybackLoadRole.VIDEO, id, bytes, PlaybackLoadPhase.COMPLETED,
            id, at - 1, null, range, range, at))
        val transfers = if (ambiguous) listOf(transfer, transfer.copy(readId = id + 1)) else listOf(transfer)
        val evidence = PlaybackEvidenceSnapshot(scope, null, null, emptyList(), transfers, emptyList(), emptyList(), null)
        complete(evidence, AssociatedOrdinaryMediaSegment(qualifiedScope, id, rendition, segment, range, duration, composition))
    }
}
