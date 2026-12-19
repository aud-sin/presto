package io.github.aud_sin.presto.tv.playback

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import io.github.aud_sin.presto.tv.AndroidPreviewCatalogue
import io.github.aud_sin.presto.tv.PrestoApplication
import io.github.aud_sin.presto.tv.measurement.BundledPreviewCatalogue
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.PendingPreviewCatalogueWrite
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueStorage
import io.github.aud_sin.presto.tv.measurement.PreviewMetadata
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.LocalPrivateDns
import io.github.aud_sin.presto.tv.network.PhysicalTransport
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.ProbeFailure
import io.github.aud_sin.presto.tv.network.VpnObservation
import io.github.aud_sin.presto.tv.playback.setup.PlaybackSetup
import io.github.aud_sin.presto.tv.playback.setup.At2Capabilities
import io.github.aud_sin.presto.tv.playback.setup.At2CapabilityAssessment
import io.github.aud_sin.presto.tv.playback.setup.At2Compatibility
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialPreparation
import io.github.aud_sin.presto.tv.playback.setup.SetupNetworkSnapshot
import io.github.aud_sin.presto.tv.playback.setup.SetupObservedNetwork
import io.github.aud_sin.presto.tv.ui.PlaybackSetupHost
import io.github.aud_sin.presto.tv.ui.UiAppearance
import io.github.aud_sin.presto.tv.ui.UiLanguage
import io.github.aud_sin.presto.tv.ui.UiPreferencesStore
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal const val PLAYBACK_SETUP_CHECKPOINT_ACTION = "io.github.aud_sin.presto.tv.PLAYBACK_SETUP_CHECKPOINT"

internal data class PlaybackSetupFixtureControls(
    val emptyProgramme: String?, val preparationDelayMs: Int, val media: String? = null,
) {
    fun write(putString: (String, String) -> Unit, putInt: (String, Int) -> Unit) {
        emptyProgramme?.let { putString(EMPTY_PROGRAMME, it) }
        putInt(PREPARATION_DELAY, preparationDelayMs)
        media?.let { putString(MEDIA, it) }
    }

    companion object {
        private const val EMPTY_PROGRAMME = "empty_programme"
        private const val PREPARATION_DELAY = "preparation_delay_ms"
        private const val MEDIA = "pre_play_fixture"

        fun read(getString: (String) -> String?, getInt: (String, Int) -> Int) =
            PlaybackSetupFixtureControls(getString(EMPTY_PROGRAMME), getInt(PREPARATION_DELAY, 0).coerceIn(0, 5_000),
                getString(MEDIA)?.takeIf { it in setOf("normal", "insufficient", "recovery", "presentation") })
    }
}

internal fun Intent.playbackSetupFixtureControls() =
    PlaybackSetupFixtureControls.read(::getStringExtra, ::getIntExtra)

internal fun playbackSetupCheckpointPreferences(activity: ComponentActivity) =
    UiPreferencesStore.open(activity).load().let { saved ->
        saved.copy(
            language = UiLanguage.entries.firstOrNull { it.tag == activity.intent.getStringExtra("language") } ?: saved.language,
            appearance = UiAppearance.entries.firstOrNull { it.key == activity.intent.getStringExtra("appearance") } ?: saved.appearance,
        )
    }

/** Retained by the non-exported activity. Its inputs never reach the ordinary catalogue or transport. */
internal class PlaybackSetupCheckpoint : ViewModel() {
    private val catalogueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var host: PlaybackSetupHost? = null
        private set

    fun enter(activity: ComponentActivity, materialFailure: Boolean) {
        if (host != null) return
        val app = activity.application as PrestoApplication
        val fixtureControls = activity.intent.playbackSetupFixtureControls()
        fun readAsset(path: String) = app.assets.open(path).bufferedReader().use { it.readText() }
        val context = app.playback.enterSetup(
            openSetup = { PlaybackSetup(DnsCatalogue.load(::readAsset)).also(::observeFixtureNetworks) },
            openPreparation = { setup ->
                delay(900)
                withContext(Dispatchers.IO) {
                    val programmes = ProgrammeCatalogue.load(::readAsset)
                    val previews = BundledPreviewCatalogue.load(programmes, ::readAsset).records.values.groupBy { it.programmeId }
                    val catalogue = AndroidPreviewCatalogue.create(::readAsset, MemoryPreviewStorage(), catalogueScope) { task, _ ->
                        if (materialFailure) return@create fixtureReply(task, "", 503)
                        val programme = task.url.pathSegments.last()
                        val rows = if (programme == fixtureControls.emptyProgramme) emptyList() else previews[programme].orEmpty()
                        fixtureReply(task, collection(programme, rows))
                    }
                    SetupMaterialPreparation(setup, catalogue, exchange = { task, control, timeoutMs ->
                        awaitFixturePreparation(control, minOf(fixtureControls.preparationDelayMs, timeoutMs))
                        val master = when (fixtureControls.media) {
                            null -> fixtureMaster
                            "presentation" -> presentationMaster
                            else -> selectorMaster
                        }
                        fixtureReply(task, master)
                    }, at2Assessment = fixtureControls.media?.let(::fixtureAssessment))
                }
            },
        ) ?: return
        host = PlaybackSetupHost(app.playback, context)
    }

    fun leave() {
        host?.leave()
        host = null
    }

    override fun onCleared() {
        leave()
        catalogueScope.cancel()
    }
}

private fun observeFixtureNetworks(setup: PlaybackSetup) {
    val link = LocalLinkDetails(null, emptyList(), emptyList(), LocalPrivateDns(false), emptyList())
    val snapshot = SetupNetworkSnapshot(VpnObservation.NOT_DETECTED, listOf(
        SetupObservedNetwork(1, PhysicalTransport.WIFI.label, true, link),
        SetupObservedNetwork(2, PhysicalTransport.ETHERNET.label, false, link),
    ))
    setup.observeNetworks({ snapshot }, { it() }, canObservePrivateDns = true) { _, _, _, _ -> Closeable {} }
}

internal class MemoryPreviewStorage : PreviewCatalogueStorage {
    private var text: String? = null

    override fun read() = text

    override fun stage(text: String) = object : PendingPreviewCatalogueWrite {
        override fun commit() { this@MemoryPreviewStorage.text = text }
        override fun close() = Unit
    }
}

private fun awaitFixturePreparation(control: ProbeControl, delayMs: Int) {
    if (delayMs == 0) return
    val stopped = CountDownLatch(1)
    control.during(stopped::countDown) {
        stopped.await(delayMs.toLong(), TimeUnit.MILLISECONDS)
        control.stopReason?.let { throw ProbeFailure(it) }
    }
}

private fun collection(programme: String, previews: List<PreviewMetadata>): String {
    val items = JSONArray()
    previews.forEach { preview ->
        val master = "https://play-edge.itunes.apple.com/offline-setup/${preview.id}/master.m3u8"
        val assets = JSONObject().put("hlsUrl", master)
        items.put(JSONObject().put("id", preview.id).put("type", "Preview").put("title", preview.title)
            .put("parentId", programme).put("playables", JSONArray().put(JSONObject().put("assets", assets))))
    }
    val shelf = JSONObject().put("id", "uts.col.Trailers.$programme").put("items", items)
    val canvas = JSONObject().put("shelves", JSONArray().put(shelf))
    return JSONObject().put("data", JSONObject().put("canvas", canvas)).toString()
}

private fun fixtureReply(task: HttpTask, body: String, code: Int = 200) = HttpReply(
    Transfer(task.url.host, if (code == 200) Outcome.COMPLETE else Outcome.HTTP_ERROR,
        route = SocketEvidence("offline_fixture"), status = code),
    body.encodeToByteArray(),
)

private val fixtureMaster = """
    #EXTM3U
    #EXT-X-STREAM-INF:BANDWIDTH=96000,CODECS="avc1.42C01E,mp4a.40.2"
    video.m3u8
""".trimIndent()

private fun fixtureAssessment(mode: String): At2CapabilityAssessment {
    var assessments = 0
    return At2CapabilityAssessment { video, audio ->
        assessments++
        val default = if (mode == "insufficient") At2Compatibility.UNKNOWN else At2Compatibility.SUPPORTED
        At2Capabilities(video.associateWith { default }, audio.associateWith {
            if (mode == "recovery" && assessments >= 3 && it.label == "Original fixture") At2Compatibility.INCOMPATIBLE
            else default
        })
    }
}

private val selectorMaster = buildString {
    appendLine("#EXTM3U")
    appendLine("""#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main",NAME="Original fixture",LANGUAGE="en-GB",DEFAULT=YES,AUTOSELECT=YES,SAMPLE-RATE=48000,CHANNELS="2",CHARACTERISTICS="public.original-content",STABLE-RENDITION-ID="original",URI="original.m3u8"""".trimEnd())
    appendLine("""#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main",NAME="Description fixture",LANGUAGE="en-GB",AUTOSELECT=YES,SAMPLE-RATE=48000,CHANNELS="2",CHARACTERISTICS="public.accessibility.describes-video",STABLE-RENDITION-ID="description",URI="description.m3u8"""".trimEnd())
    appendLine("""#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="alternate",NAME="French fixture",LANGUAGE="fr-CA",DEFAULT=YES,AUTOSELECT=YES,SAMPLE-RATE=48000,CHANNELS="2",STABLE-RENDITION-ID="french",URI="french.m3u8"""".trimEnd())
    for ((index, size) in listOf("1920x1080", "1280x720", "1280x720", "960x540", "854x480", "640x360", "426x240", "640x360").withIndex()) {
        val average = if (index == 5) "" else "AVERAGE-BANDWIDTH=${1_104_000 + index * 8_000},"
        val group = if (index == 7) "alternate" else "main"
        appendLine("#EXT-X-STREAM-INF:BANDWIDTH=1500000,${average}CODECS=\"avc1.640028,mp4a.40.2\"," +
            "RESOLUTION=$size,FRAME-RATE=30,VIDEO-RANGE=SDR,STABLE-VARIANT-ID=\"selector-$index\",AUDIO=\"$group\"")
        appendLine("video-$index.m3u8")
    }
}

private val presentationMaster = buildString {
    appendLine("#EXTM3U")
    // The Audio codec precedes the Video codec, including on the two otherwise matching Video rows.
    fun variant(id: String, group: String, audioCodec: String, videoCodec: String = "avc1.640028") {
        appendLine("""#EXT-X-STREAM-INF:BANDWIDTH=1500000,AVERAGE-BANDWIDTH=1200000,CODECS="$audioCodec,$videoCodec",RESOLUTION=1280x720,FRAME-RATE=30,VIDEO-RANGE=SDR,STABLE-VARIANT-ID="$id",AUDIO="$group"""")
        appendLine("video-$id.m3u8")
    }
    fun rendition(id: String, group: String, language: String, channels: String, extra: String = "") {
        appendLine("""#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="$group",NAME="$id fixture",LANGUAGE="$language",AUTOSELECT=YES,SAMPLE-RATE=48000,CHANNELS="$channels",STABLE-RENDITION-ID="$id",${extra}URI="$id.m3u8"""")
    }
    rendition("aac", "aac", "en-GB", "2", """DEFAULT=YES,CHARACTERISTICS="public.original-content",""")
    variant("avc", "aac", "mp4a.40.2")
    variant("hevc", "aac", "mp4a.40.2", "hvc1.1.6.L93.B0")
    rendition("atmos", "atmos", "fr-CA", "16/JOC")
    variant("atmos", "atmos", "ec-3")
    rendition("plus", "plus", "es-ES", "6")
    variant("plus", "plus", "ec-3")
    rendition("dd", "dd", "it-IT", "6")
    variant("dd", "dd", "ac-3")
    // MPEG-1 Audio with two channels has a fixed layout. The other channel counts do not establish one.
    val longLanguage = "de-Latn-DE-1901-u-ca-islamic-civil-co-phonebk-hc-h23-nu-fullwide"
    val description = """CHARACTERISTICS="public.accessibility.describes-video","""
    rendition("long-one", "mpeg", longLanguage, "2", description)
    rendition("long-two", "mpeg", longLanguage, "2", description)
    variant("mpeg", "mpeg", "mp4a.6B")
}
