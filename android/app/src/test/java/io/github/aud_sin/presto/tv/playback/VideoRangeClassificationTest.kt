package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoRangeClassificationTest {
    @Test fun transferAndStaticMetadataQualifyOnlyTheEstablishedRange() {
        val pq = VideoColourEvidence(transfer = VideoTransfer.PQ, bt2020 = true, lumaBitDepth = 10)
        assertEquals(SDR, classifyVideoRange(VideoColourEvidence(transfer = VideoTransfer.SDR)).range)
        assertEquals(HLG, classifyVideoRange(VideoColourEvidence(transfer = VideoTransfer.HLG)).range)
        assertEquals(PQ, classifyVideoRange(pq).range)
        assertEquals(HDR10, classifyVideoRange(pq.copy(staticHdrMetadata = true)).range)
        assertEquals(PQ, classifyVideoRange(pq.copy(staticHdrMetadata = true, bt2020 = null)).range)
        assertEquals(PQ, classifyVideoRange(pq.copy(staticHdrMetadata = true, chromaBitDepth = 8)).range)
        assertEquals(UNKNOWN, classifyVideoRange(VideoColourEvidence()).range)
    }

    @Test fun nativeFormatRetainsOnlyTheColourScalars() {
        val format = Format.Builder().setSampleMimeType("video/hevc").setCodecs("hvc1.2.4.L153.B0")
            .setColorInfo(ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020)
                .setColorTransfer(C.COLOR_TRANSFER_ST2084).setLumaBitdepth(10).setChromaBitdepth(10)
                .setHdrStaticInfo(byteArrayOf(1)).build()).build()
        val evidence = format.videoColourEvidence()
        assertEquals(VideoColourEvidence("video/hevc", "hvc1.2.4.L153.B0", true, VideoTransfer.PQ, 10, 10, true), evidence)
        assertEquals(HDR10, classifyVideoRange(evidence).range)
    }

    @Test fun dolbyCodecProfilesAreIndependentOfLevelAndBaseTransfer() {
        for ((codec, profile) in listOf("dvh1.08.06" to 8, "dvhe.05.09" to 5,
            "dva1.09.02" to 9, "dvav.09.03" to 9, "dav1.10.08" to 10)) {
            for (transfer in listOf(VideoTransfer.PQ, VideoTransfer.HLG)) {
                assertEquals(VideoRangeClassification(DOLBY_VISION, profile),
                    classifyVideoRange(VideoColourEvidence(codecs = codec, transfer = transfer)))
            }
        }
        assertEquals(PQ, classifyVideoRange(VideoColourEvidence(codecs = "dvh1.08", transfer = VideoTransfer.PQ)).range)
        assertEquals(UNKNOWN, classifyVideoRange(VideoColourEvidence(codecs = "dvh1.99.99")).range)
        assertEquals(VideoRangeClassification(DOLBY_VISION),
            classifyVideoRange(VideoColourEvidence(mimeType = "video/dolby-vision")))
        val declaration = VideoRangeDeclaration(supplementalCodecs = listOf("dvh1.08.06/db4h"), videoRange = "HLG")
        assertEquals(VideoRangeClassification(DOLBY_VISION, 8), classifyVideoRange(declaration))
    }

    @Test fun hdr10PlusNeedsAValidSupplementalHevcCodecAndExactBrand() {
        fun classify(codec: String, range: String = "PQ") = classifyVideoRange(
            VideoRangeDeclaration(supplementalCodecs = listOf(codec), videoRange = range)).range
        assertEquals(HDR10_PLUS, classify("hvc1.2.4.L153.B0/cdm4"))
        assertEquals(PQ, classify("hvc1.2.4.L153.B0/cdm40"))
        assertEquals(PQ, classify("mp4a.40.2/cdm4"))
        assertEquals(PQ, classify("hvc1/cdm4"))
        assertEquals(PQ, classify("cdm4"))
        assertEquals(UNKNOWN, classify("hvc1.2.4.L153.B0/cdm4", "HLG"))
        assertEquals(SDR, classifyVideoRange(VideoRangeDeclaration(videoRange = "SDR")).range)
        assertEquals(HLG, classifyVideoRange(VideoRangeDeclaration(videoRange = "HLG")).range)
    }

    @Test fun onlyCompatibleEvidenceFromTheSameSampleCanBeCombined() {
        val native = ObservedVideoRange(VideoRangeClassification(PQ), ReportSource.LOGICAL_MEDIA, 1)
        val declared = ObservedVideoRange(VideoRangeClassification(DOLBY_VISION, 8), ReportSource.ORIGINAL_DECLARATION, 1)
        assertEquals(declared, selectVideoRange(native, declared))
        assertEquals(declared, selectVideoRange(native.copy(classification = VideoRangeClassification(HLG)), declared))
        assertNull(selectVideoRange(native, declared.copy(classification = VideoRangeClassification(SDR))))
        val plus = declared.copy(classification = VideoRangeClassification(HDR10_PLUS))
        assertEquals(plus, selectVideoRange(native, plus))
    }
}
