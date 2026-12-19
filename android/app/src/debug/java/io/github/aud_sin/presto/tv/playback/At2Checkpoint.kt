package io.github.aud_sin.presto.tv.playback

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaLibraryInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.playback.setup.At2Compatibility
import io.github.aud_sin.presto.tv.playback.setup.At2Initialisation
import io.github.aud_sin.presto.tv.playback.setup.NativeAt2Assessment
import io.github.aud_sin.presto.tv.playback.setup.NativeAt2Assessment.AudioStage
import io.github.aud_sin.presto.tv.playback.setup.assessAt2
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val AT2_CHECKPOINT_INPUT = "at2_checkpoint_input"
private const val TAG = "PrestoD1E2"
private const val INPUT_LIMIT = 2048L
private const val ATTEMPT_MS = 4_000L

/** The existing Debug entry consumes this app-private fixture once. */
internal fun consumeAt2CheckpointInput(context: Context): String? {
    val input = File(context.noBackupFilesDir, "d1-e2.input")
    if (!input.isFile) return null
    val content = try {
        if (input.length() in 1..INPUT_LIMIT) input.readText() else ""
    } catch (_: java.io.IOException) {
        ""
    }
    return if (input.delete()) content else ""
}

@OptIn(UnstableApi::class)
internal suspend fun runAt2Checkpoint(context: Context, input: String) = coroutineScope {
    val run = SystemClock.elapsedRealtime()
    val original = input.substringAfter('\n', "")
    val uri = input.substringBefore('\n').trim().toHttpUrlOrNull()
    val manifest = uri?.let { runCatching { parseHlsManifest(original, it) }.getOrNull() }
    if (manifest == null || manifest.variants.size != 1 || manifest.audio.size != 1) {
        Log.i(TAG, "run=$run input=rejected")
        return@coroutineScope
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        .joinToString("") { "%02x".format(it) }
    val outputs = context.getSystemService(AudioManager::class.java)
        ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.map { it.type }?.distinct()?.sorted()
    Log.i(TAG, "run=$run input=accepted sha256=$digest api=${Build.VERSION.SDK_INT} media3=${MediaLibraryInfo.VERSION} outputTypes=$outputs")
    for (mode in Mode.entries) {
        val start = SystemClock.elapsedRealtime()
        val task = async {
            withTimeoutOrNull(ATTEMPT_MS) {
                val job = requireNotNull(currentCoroutineContext()[Job])
                val observation = At2CheckpointObservation(run, mode) { job.cancel() }
                assessAt2(original, manifest, NativeAt2Assessment(context, observation))
            }
        }
        val result = try {
            when (task.await()) {
                is At2Initialisation.ExactRequest -> "positive_correlation"
                At2Initialisation.Blocked -> "blocked"
                At2Initialisation.Conflict -> "conflict"
                null -> "timed_out"
                else -> "insufficient"
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            "cancelled"
        }
        Log.i(TAG, "run=$run mode=$mode outcome=$result elapsedMs=${SystemClock.elapsedRealtime() - start}")
    }
    Log.i(TAG, "run=$run finished=true")
}

private enum class Mode { NORMAL, CONTROLLED_FAILURE, CONTROLLED_CANCELLATION, CONTROLLED_INVALIDATION }

/** Reflects the pinned Media3 instances for observation only, on the owning Looper. */
@OptIn(UnstableApi::class)
private class At2CheckpointObservation(
    private val run: Long,
    private val mode: Mode,
    private val cancel: () -> Unit,
) : NativeAt2Assessment.Observation {
    private var receiver: Any? = null

    override fun video(format: Format, flags: Int?, result: At2Compatibility) {
        log("video mime=${format.sampleMimeType} codec=${format.codecs} width=${format.width} height=${format.height} " +
            "fps=${format.frameRate} drm=${format.drmInitData != null} flags=$flags formatSupport=" +
            "${flags?.let(RendererCapabilities::getFormatSupport)} result=$result main=${onMain()}")
    }

    override fun audio(format: Format, flags: Int, direct: Boolean, pcm: Boolean, result: At2Compatibility) {
        log("audio mime=${format.sampleMimeType} codec=${format.codecs} channels=${format.channelCount} " +
            "sampleRate=${format.sampleRate} flags=$flags formatSupport=${RendererCapabilities.getFormatSupport(flags)} " +
            "offload=${RendererCapabilities.getAudioOffloadSupport(flags)} direct=$direct pcm16=$pcm result=$result main=${onMain()}")
    }

    override fun resources(stage: AudioStage, provider: AudioTrackAudioOutputProvider, sink: DefaultAudioSink,
        renderer: MediaCodecAudioRenderer) {
        val liveReceiver = read(provider, AudioTrackAudioOutputProvider::class.java, "audioCapabilitiesReceiver")
        liveReceiver.getOrNull()?.let { receiver = it }
        val active = receiver
        fun receiverField(name: String) = active?.let { read(it, it.javaClass, name) }
        val configuredRoute = (receiverField("routedDevice")?.getOrNull() as? AudioDeviceInfo)?.type
        val handler = receiverField("handler")?.getOrNull() as? Handler
        val registered = receiverField("registered")?.getOrNull()
        val callback = receiverField("audioDeviceCallback")?.isPresent()?.toString()
        val hdmi = receiverField("hdmiAudioPlugBroadcastReceiver")?.isPresent()?.toString()
        val settings = receiverField("externalSurroundSoundSettingObserver")?.isPresent()?.toString()
        val capabilities = sink.audioCapabilities != null
        val attributes = sink.audioAttributes
        log("stage=$stage main=${onMain()} rendererState=${renderer.state} codecPresent=" +
            "${read(renderer, MediaCodecRenderer::class.java, "codec").isPresent()} audioOutputPresent=" +
            "${read(sink, DefaultAudioSink::class.java, "audioOutput").isPresent()} " +
            "receiverPresent=${liveReceiver.isPresent()} registered=$registered callbackObject=$callback " +
            "hdmiReceiverObject=$hdmi settingsObserverObject=$settings handlerMain=${handler?.looper?.let { it === Looper.getMainLooper() }} " +
            "capabilities=$capabilities routedType=$configuredRoute usage=${attributes.usage} " +
            "contentType=${attributes.contentType} attributeFlags=${attributes.flags}")
        if (stage == AudioStage.LISTENER_ADDED && mode == Mode.CONTROLLED_FAILURE) {
            log("injected=post_listener_initialisation_failure")
            throw IllegalArgumentException("Controlled assessment initialisation failure.")
        }
    }

    override fun audioQueriesFinished(listener: AudioOutputProvider.Listener) {
        when (mode) {
            Mode.CONTROLLED_CANCELLATION -> {
                log("injected=cancel_with_receiver_owned")
                cancel()
            }
            Mode.CONTROLLED_INVALIDATION -> {
                log("injected=format_support_changed_callback")
                listener.onFormatSupportChanged()
            }
            else -> Unit
        }
    }

    override fun audioContext(valid: Boolean) = log("contextValid=$valid")

    private fun log(message: String) {
        Log.i(TAG, "run=$run mode=$mode $message")
    }

    private fun onMain() = Looper.myLooper() === Looper.getMainLooper()

    private fun read(instance: Any, owner: Class<*>, field: String): Result<Any?> = runCatching {
        owner.getDeclaredField(field).apply { isAccessible = true }.get(instance)
    }

    private fun Result<Any?>.isPresent(): Boolean? = if (isSuccess) getOrNull() != null else null
}
