package io.github.aud_sin.presto.tv.playback.setup

import android.content.Context
import android.media.AudioManager
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Matches the default renderer construction used by the playback attempt. */
@OptIn(UnstableApi::class)
internal class NativeAt2Assessment(
    private val context: Context,
    private val observation: Observation? = null,
) : At2CapabilityAssessment {
    internal interface Observation {
        fun video(format: Format, flags: Int?, result: At2Compatibility) = Unit
        fun audio(format: Format, flags: Int, direct: Boolean, pcm: Boolean, result: At2Compatibility) = Unit
        fun resources(stage: AudioStage, provider: AudioTrackAudioOutputProvider,
            sink: DefaultAudioSink, renderer: MediaCodecAudioRenderer) = Unit
        fun audioQueriesFinished(listener: AudioOutputProvider.Listener) = Unit
        fun audioContext(valid: Boolean) = Unit
    }

    internal enum class AudioStage { LISTENER_ADDED, QUERIED, LISTENER_REMOVED, RELEASED }

    override suspend fun assess(video: List<Format>, audio: List<Format>): At2Capabilities? {
        if (video.isEmpty() || audio.isEmpty()) return null
        val videoEvidence = withContext(Dispatchers.Default) {
            video.associateWith { format ->
                yield()
                val flags = try {
                    MediaCodecVideoRenderer.supportsFormat(context, MediaCodecSelector.DEFAULT, format)
                } catch (_: MediaCodecUtil.DecoderQueryException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
                val result = when {
                    flags == null -> At2Compatibility.UNKNOWN
                    format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
                        RendererCapabilities.getDecoderSupport(flags) == RendererCapabilities.DECODER_SUPPORT_FALLBACK_MIMETYPE ->
                        At2Compatibility.UNKNOWN
                    else -> support(flags)
                }
                observation?.video(format, flags, result)
                result
            }
        }
        val audioEvidence = try {
            withContext(Dispatchers.Main) { assessAudio(audio) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        } ?: return null
        return At2Capabilities(videoEvidence, audioEvidence.formats, audioEvidence.isCurrent)
    }

    private class AudioEvidence(val formats: Map<Format, At2Compatibility>, val isCurrent: () -> Boolean)

    private suspend fun assessAudio(formats: List<Format>): AudioEvidence? {
        check(Looper.myLooper() === Looper.getMainLooper())
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return null
        val devices = outputDevices(audioManager)
        val cleanup = currentCoroutineContext()[SetupWork]?.cleanup ?: AssessmentCleanup()
        cleanup.pending()
        val provider = try {
            AudioTrackAudioOutputProvider.Builder(context).build()
        } catch (_: RuntimeException) {
            cleanup.notConfirmable()
            return null
        }
        val sink = try {
            DefaultAudioSink.Builder(context).setAudioOutputProvider(provider).build()
        } catch (_: RuntimeException) {
            cleanup.release(confirmable = false) { provider.release() }
            return null
        }
        val renderer = try {
            MediaCodecAudioRenderer(context, MediaCodecSelector.DEFAULT, null, null, sink)
        } catch (_: RuntimeException) {
            cleanup.release(confirmable = false) { sink.release() }
            return null
        }
        var routeChanged = false
        val routeListener = AudioOutputProvider.Listener { routeChanged = true }
        try {
            val capabilities = renderer.capabilities
            renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
            sink.setAudioAttributes(AudioAttributes.DEFAULT)
            provider.addListener(routeListener)
            observation?.resources(AudioStage.LISTENER_ADDED, provider, sink, renderer)
            val results = formats.associateWith { format ->
                yield()
                val flags = capabilities.supportsFormat(format)
                val direct = sink.supportsFormat(format)
                fun supportsPcm(candidate: Format) = sink.supportsFormat(
                    Util.getPcmFormat(C.ENCODING_PCM_16BIT, candidate.channelCount, candidate.sampleRate),
                )
                val pcm = format.sampleRate != Format.NO_VALUE && supportsPcm(format)
                val result = assessAudioRate(format, support(flags), direct || pcm) { candidate ->
                    support(capabilities.supportsFormat(candidate)) == At2Compatibility.SUPPORTED &&
                        (sink.supportsFormat(candidate) || supportsPcm(candidate))
                }
                observation?.audio(format, flags, direct, pcm, result)
                result
            }
            observation?.resources(AudioStage.QUERIED, provider, sink, renderer)
            observation?.audioQueriesFinished(routeListener)
            yield()
            val valid = !routeChanged && devices == outputDevices(audioManager)
            observation?.audioContext(valid)
            return if (valid) AudioEvidence(results) {
                runCatching { devices == outputDevices(audioManager) }.getOrDefault(false)
            } else null
        } catch (_: ExoPlaybackException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } finally {
            cleanup.release {
                try {
                    provider.removeListener(routeListener)
                    observation?.resources(AudioStage.LISTENER_REMOVED, provider, sink, renderer)
                } finally {
                    renderer.release()
                    observation?.resources(AudioStage.RELEASED, provider, sink, renderer)
                }
            }
        }
    }

    private fun outputDevices(manager: AudioManager): Set<Int> =
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.id }.toSet()

    private fun support(flags: Int): At2Compatibility = when (RendererCapabilities.getFormatSupport(flags)) {
        C.FORMAT_HANDLED -> At2Compatibility.SUPPORTED
        C.FORMAT_UNSUPPORTED_TYPE -> At2Compatibility.INCOMPATIBLE
        else -> At2Compatibility.UNKNOWN
    }
}

/** A capability query may skip an absent rate or use a platform default. Neither establishes coverage. */
@OptIn(UnstableApi::class)
internal inline fun assessAudioRate(format: Format, renderer: At2Compatibility, outputSupported: Boolean,
    supportsAtRate: (Format) -> Boolean): At2Compatibility {
    if (renderer != At2Compatibility.SUPPORTED) return renderer
    if (format.sampleRate != Format.NO_VALUE) {
        return if (outputSupported) At2Compatibility.SUPPORTED else At2Compatibility.UNKNOWN
    }

    // Cover the AC-3 base rates and reduced-rate extensions, and both E-AC-3 rate codes.
    // These Formats are queries only. The declaration and its native member retain their unknown rate.
    val rates = when (format.sampleMimeType) {
        MimeTypes.AUDIO_AC3 -> ac3Rates
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> eac3Rates
        else -> return At2Compatibility.UNKNOWN
    }
    return if (rates.all { supportsAtRate(format.buildUpon().setSampleRate(it).build()) }) {
        At2Compatibility.SUPPORTED
    } else At2Compatibility.UNKNOWN
}

private val eac3Rates = intArrayOf(48_000, 44_100, 32_000, 24_000, 22_050, 16_000)
private val ac3Rates = eac3Rates + intArrayOf(12_000, 11_025, 8_000)
