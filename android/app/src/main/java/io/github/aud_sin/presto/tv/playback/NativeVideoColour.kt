package io.github.aud_sin.presto.tv.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi

@OptIn(UnstableApi::class)
internal fun Format.videoColourEvidence(): VideoColourEvidence {
    val colour = colorInfo
    return VideoColourEvidence(sampleMimeType, codecs,
        colour?.colorSpace?.takeIf { it != Format.NO_VALUE }?.let { it == C.COLOR_SPACE_BT2020 },
        when (colour?.colorTransfer) {
            C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_SRGB, C.COLOR_TRANSFER_GAMMA_2_2 -> VideoTransfer.SDR
            C.COLOR_TRANSFER_ST2084 -> VideoTransfer.PQ
            C.COLOR_TRANSFER_HLG -> VideoTransfer.HLG
            else -> null
        },
        colour?.lumaBitdepth?.takeIf { it > 0 },
        colour?.chromaBitdepth?.takeIf { it > 0 },
        colour?.hdrStaticInfo?.isNotEmpty() == true)
}
