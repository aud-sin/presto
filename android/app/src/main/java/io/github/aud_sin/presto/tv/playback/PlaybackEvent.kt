package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange

/** Association and a receipt bound for an observation from an existing renderer stream. */
internal data class RendererEvidence(val media: Any, val period: Any, val receivedAtMs: Long)

internal data class PlaybackEvent(
    val id: Long,
    val media: Any,
    val positionMs: Long?,
    val occurrence: Occurrence,
    val detail: Detail,
) {
    sealed interface Occurrence {
        val latestPossibleMs: Long

        /** The source order is known, with no original timestamp in the format callback. */
        data class RendererInput(val evidence: RendererEvidence) : Occurrence {
            override val latestPossibleMs get() = evidence.receivedAtMs
        }

        data class FirstFrame(val renderedAtMs: Long?, val evidence: RendererEvidence) : Occurrence {
            override val latestPossibleMs get() = renderedAtMs ?: evidence.receivedAtMs
        }

        data class TerminalDecision(val decidedAtMs: Long) : Occurrence {
            override val latestPossibleMs get() = decidedAtMs
        }

        data class SampleRead(val receivedAtMs: Long) : Occurrence {
            override val latestPossibleMs get() = receivedAtMs
        }

        data class Rebuffering(val startedAtMs: Long, override val latestPossibleMs: Long) : Occurrence
    }

    sealed interface Detail {
        data class Started(val durationMs: Long?) : Detail
        data class QualityChanged(val previous: VideoQuality, val current: VideoQuality,
            val previousEvidence: RendererEvidence, val previousRange: SetupVideoRange? = null,
            val currentRange: SetupVideoRange? = null) : Detail
        data class AudioFormatChanged(val previous: AudioInputFormat, val current: AudioInputFormat,
            val previousEvidence: RendererEvidence) : Detail
        data class AudioTrackChanged(val previous: EffectiveMediaMember, val current: EffectiveMediaMember) : Detail
        data class Rebuffered(val lowerBoundMs: Long, val interrupted: Boolean, val ongoing: Boolean = false) : Detail
        data object Completed : Detail
        data class Error(val code: Int?) : Detail
    }
}

internal data class AudioInputFormat(val mimeType: String, val channels: Int?, val sampleRate: Int?) {
    fun differsFrom(previous: AudioInputFormat): Boolean =
        mimeType != previous.mimeType ||
            (channels != null && previous.channels != null && channels != previous.channels) ||
            (sampleRate != null && previous.sampleRate != null && sampleRate != previous.sampleRate)
}

internal fun RendererInput.audioInputFormat(): AudioInputFormat? {
    val mime = mimeType?.takeIf { it.startsWith("audio/") } ?: return null
    return AudioInputFormat(mime, channels, sampleRate)
}

internal data class VideoQuality(val width: Int, val height: Int) {
    val resolutionClass get() = when (width) {
        7680 -> "8K"
        3840 -> "4K"
        2560 -> "1440p"
        1920 -> "1080p"
        1280 -> "720p"
        960 -> "540p"
        854 -> "480p"
        640 -> "360p"
        426 -> "240p"
        else -> null
    }
}

internal fun RendererInput.videoQuality(): VideoQuality? {
    val width = width?.takeIf { it > 0 } ?: return null
    val height = height?.takeIf { it > 0 } ?: return null
    return VideoQuality(width, height)
}
