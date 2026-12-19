package io.github.aud_sin.presto.tv.playback.setup

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities.ADAPTIVE_NOT_SEAMLESS
import androidx.media3.exoplayer.RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
import androidx.media3.exoplayer.RendererCapabilities.ADAPTIVE_SEAMLESS
import androidx.media3.exoplayer.RendererCapabilities.TUNNELING_NOT_SUPPORTED
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsRedundantGroup
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.EmptySampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection.Definition
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.trackselection.MappingTrackSelector.MappedTrackInfo
import androidx.media3.exoplayer.upstream.BandwidthMeter
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.playback.NativeHlsMemberAssociation
import io.github.aud_sin.presto.tv.playback.NativeExactSelection
import io.github.aud_sin.presto.tv.playback.ExactSelectionFailure
import io.github.aud_sin.presto.tv.playback.PreparedHlsMaster
import io.github.aud_sin.presto.tv.playback.PreparedHlsPeriodMembers
import io.github.aud_sin.presto.tv.playback.preserveSteeringAudioGroups
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class NativeSelectionQualificationTest {
    @Test fun nativeMasterMembersJoinAcrossOrderAndDuplicateUrlsRemainUnresolved() {
        val original = master(listOf(low, french, high), includeIFrame = true)
        val declarations = parseHlsManifest(original, base)
        val native = nativeMaster(original)
        val received = prepared(original, declarations, native)
        val ordinary = native.variantGroups().filter { it.groupKey.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
        assertEquals(listOf(0, 2, 3), ordinary.map { it.indicesInMultivariantPlaylist.single() })
        assertEquals(listOf("low", "french", "high"), declarations.variants.map { it.stableId.value })
        assertEquals(ordinary[0].groupKey.format, ordinary[1].groupKey.format)
        assertNotSame(videoIdentity(received, ordinary[0]), videoIdentity(received, ordinary[1]))
        val reversed = withVariants(native, native.variants.reversed())
        val reversedMembers = reversed.variantGroups().filter { it.groupKey.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
        val reversedReceipt = prepared(original, declarations, native, reversed)
        assertEquals(declarations.logicalVideos.map { it.identity }.asReversed(),
            reversedMembers.map { videoIdentity(reversedReceipt, it) })
        assertEquals(declarations.logicalAudio.map { it.identity },
            native.audioGroups().map { audioIdentity(received, it) })

        val collision = master(listOf(low, low.copy(id = "other-id"), high))
        val ambiguous = parseHlsManifest(collision, base)
        val deduplicated = nativeMaster(collision)
        assertEquals(3, ambiguous.variants.size)
        assertEquals(2, deduplicated.variants.size)
        assertNull(videoIdentity(prepared(collision, ambiguous, deduplicated), deduplicated.variantGroups().first()))

        val unrelated = master(listOf(low.copy(path = "unrelated.m3u8"), french, high),
            mainAudioPath = "unrelated-audio.m3u8")
        val weakMatch = parseHlsManifest(unrelated, base)
        assertEquals(declarations.variants.first().bandwidth.value, weakMatch.variants.first().bandwidth.value)
        assertEquals(declarations.audio.first().name.value, weakMatch.audio.first().name.value)
        assertEquals(declarations.audio.first().language.value, weakMatch.audio.first().language.value)
        assertNull(PreparedHlsMaster.receive(SetupMaterialEvidence(base, weakMatch, unrelated), original, native, native))
        val mismatched = prepared(unrelated, weakMatch, native)
        assertNull(videoIdentity(mismatched, ordinary.first()))
        assertNull(audioIdentity(mismatched, native.audioGroups().first()))
    }

    @Test fun nativeRedundancyRetainsProvenanceAfterAConstructedPathwayNormalisation() {
        val original = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=900000,AVERAGE-BANDWIDTH=600000,CODECS="avc1.64001f",RESOLUTION=640x360,STABLE-VARIANT-ID="main",PATHWAY-ID="one"
            https://fixture-one.apple.com/fixture/video.m3u8?v=1
            #EXT-X-STREAM-INF:BANDWIDTH=900000,AVERAGE-BANDWIDTH=600001,CODECS="avc1.64001f",RESOLUTION=640x360,STABLE-VARIANT-ID="main",PATHWAY-ID="two"
            https://fixture-two.apple.com/fixture/video.m3u8?v=1
        """.trimIndent()
        val declarations = parseHlsManifest(original, base)
        val raw = nativeMaster(original)
        assertEquals(2, raw.variantGroups().size)
        // Construct the average-only native view. The Android Uri shim cannot run the steering adapter.
        val adapted = withVariants(raw, raw.variants.asReversed().map { variant ->
            variant.copyWithFormat(variant.format.buildUpon().setAverageBitrate(600_001).build())
        })
        val group = adapted.variantGroups().single()
        val identity = requireNotNull(declarations.logicalVideos.single().identity)
        val receipt = prepared(original, declarations, raw, adapted)
        assertSame(identity, videoIdentity(receipt, group))
        assertEquals(listOf(600_000uL, 600_001uL), declarations.variants.map { it.averageBandwidth.value })
        assertEquals(listOf(600_000, 600_001), raw.variants.map { it.format.averageBitrate })
        assertEquals(600_001, group.groupKey.format.averageBitrate)
        assertSame(raw.variants.last().format.metadata, adapted.variants.first().format.metadata)
        assertEquals(setOf("one", "two"), group.allPathwayIds)
        val origins = group.indicesInMultivariantPlaylist.map { requireNotNull(receipt.variantOrigin(StreamKey(0, it))) }
        assertEquals(listOf(600_001, 600_000), origins.map { it.originalFormat.averageBitrate })
        assertTrue(origins.all { it.adaptedFormat.averageBitrate == 600_001 && it.identity === identity })
        val video = TrackGroup("video", group.groupKey.format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H264).build())
        var keys = origins.map { it.key }
        val receiver = PreparedHlsPeriodMembers(receipt, MediaPeriodId(Any()), TrackGroupArray(video),
            listOf(group), emptyList()) { keys }
        val first = receiver.receive(receipt, video, 0) as NativeHlsMemberAssociation.Received
        assertEquals(2, first.origins.size)
        group.setCurrentPathwayId("one")
        val fallback = receiver.receive(receipt, video, 0) as NativeHlsMemberAssociation.Received
        assertSame(identity, fallback.identity)
        assertEquals(group.getPlaylistUrl("one"), fallback.playlist)
        keys = keys.take(1)
        assertSame(NativeHlsMemberAssociation.Unresolved, receiver.receive(receipt, video, 0))
    }

    @Test fun actualIndexCapabilitiesExposeTheNonContiguousSubsetDiscrepancy() {
        val video = videoGroup(6)
        val unsupported = RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        val flags = intArrayOf(unsupported, seamless, unsupported, seamless, seamless, seamless)
        val mapped = mappedVideo(video, flags)
        val lawful = intArrayOf(1, 3, 5)
        assertEquals(C.FORMAT_UNSUPPORTED_SUBTYPE, mapped.getTrackSupport(0, 0, 0))
        assertEquals(ADAPTIVE_SEAMLESS, actualAdaptation(mapped, 0, lawful, ADAPTIVE_NOT_SUPPORTED))
        assertEquals(ADAPTIVE_NOT_SUPPORTED, mapped.getAdaptiveSupport(0, 0, lawful))

        val allHandled = mappedVideo(video, IntArray(video.length) { seamless })
        assertEquals(C.FORMAT_HANDLED, allHandled.getTrackSupport(0, 0, 5))
        assertEquals(ADAPTIVE_SEAMLESS, actualAdaptation(allHandled, 0, intArrayOf(2, 3, 4), ADAPTIVE_NOT_SUPPORTED))
        assertArrayEquals(lawful, Definition(video, *lawful).tracks)
    }

    @Test fun mixedMimeNeedsRendererAndPolicySupportAndOneDefinitionCannotSpanGroups() {
        val avc = videoGroup(1).getFormat(0)
        val hevc = avc.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).build()
        val mixed = TrackGroup("mixed", avc, hevc)
        val mixedLimit = ADAPTIVE_NOT_SEAMLESS
        val mapped = mappedVideo(mixed, intArrayOf(seamless, seamless), mixedLimit)
        val indices = intArrayOf(0, 1)
        val support = actualAdaptation(mapped, 0, indices, mixedLimit)
        assertEquals(mixedLimit, support)
        assertEquals(support, mapped.getAdaptiveSupport(0, 0, indices))
        assertEquals(ADAPTIVE_NOT_SUPPORTED, actualAdaptation(mapped, 0, indices, ADAPTIVE_NOT_SUPPORTED))
        val strict = DefaultTrackSelector.Parameters.Builder().setAllowVideoMixedMimeTypeAdaptiveness(true)
            .setAllowVideoNonSeamlessAdaptiveness(false).build()
        assertTrue(strict.allowVideoMixedMimeTypeAdaptiveness)
        assertFalse(strict.allowVideoNonSeamlessAdaptiveness)
        assertTrue(support < ADAPTIVE_SEAMLESS)

        val separate = TrackGroup("separate", hevc)
        assertNull(completeDefinition(listOf(mixed to 0, separate to 0)))
        assertArrayEquals(indices, requireNotNull(completeDefinition(listOf(mixed to 0, mixed to 1))).tracks)
    }

    @Test fun oneCompatibilitySnapshotBuildsBothDefinitionsAndRetainsLogicalAutomatic() = runBlocking {
        val original = master(listOf(low, french, high))
        val declarations = parseHlsManifest(original, base)
        val compatibility = assessPlaybackCompatibility(original, declarations, supportedFormats)
        val initial = compatibility.initialAudio() as At2Initialisation.ExactRequest
        val audio = ExactSetupAudio(initial.identity)
        val native = nativeMaster(original)
        val receipt = prepared(original, declarations, native)
        val members = native.variantGroups()
        val identities = members.map { requireNotNull(videoIdentity(receipt, it)) }
        // These TrackGroups model one selector invocation. No HLS MediaPeriod created them.
        val video = TrackGroup("video", *members.map {
            it.groupKey.format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H264).build()
        }.toTypedArray())
        val main = native.audioGroups().single { it.groupKey.stableId == "main-audio" }
        val audioGroup = TrackGroup("audio", main.groupKey.format)
        assertSame(audio.identity, audioIdentity(receipt, main))
        val fixed = FixedSetupVideo(identities.last())
        val fixedOptions = compatibility.options(fixed, audio)
        val automatic = compatibility.options(AutomaticSetupVideo, audio)
        assertEquals(SetupMediaValidity.SUPPORTED, fixedOptions.validity)
        assertEquals(listOf(0, 2), automatic.video.map { identities.indexOf(it.request.identity) })
        assertTrue(fixedOptions.contains(audio))
        val incompatible = FixedSetupVideo(identities[1])
        val incompatibleOptions = compatibility.options(incompatible, audio)
        assertFalse(incompatibleOptions.contains(audio))
        assertFalse(compatibility.options(AutomaticSetupVideo, null).automatic)

        val audioDefinition = Definition(audioGroup, 0)
        val bindings = identities.mapIndexed { index, identity -> identity to (video to index) }.toMap()
        val fixedVideo = videoDefinition(fixed, fixedOptions, bindings)
        val automaticVideo = videoDefinition(AutomaticSetupVideo, automatic, bindings)
        assertNull(videoDefinition(incompatible, incompatibleOptions, bindings))
        assertNull(definitions(audioDefinition, videoDefinition(AutomaticSetupVideo, automatic, bindings - identities.last())))
        assertNull(definitions(null, automaticVideo))

        val fixedNative = select(requireNotNull(definitions(audioDefinition, fixedVideo)))
        assertTrue(fixedNative.all { it is FixedTrackSelection })
        assertEquals(2, requireNotNull(fixedNative[1]).getIndexInTrackGroup(0))
        val adaptiveNative = select(requireNotNull(definitions(audioDefinition, automaticVideo)))
        assertTrue(adaptiveNative[0] is FixedTrackSelection)
        val adaptive = adaptiveNative[1] as AdaptiveTrackSelection
        assertEquals(setOf(0, 2), (0 until adaptive.length()).map(adaptive::getIndexInTrackGroup).toSet())

        val singletonCompatibility = assessPlaybackCompatibility(original, declarations) { videos, audios ->
            At2Capabilities(videos.associateWith { format ->
                if (format.peakBitrate == high.bitrate) At2Compatibility.INCOMPATIBLE else At2Compatibility.SUPPORTED
            }, audios.associateWith { At2Compatibility.SUPPORTED })
        }
        val singletonAudio = singletonCompatibility.initialAudio() as At2Initialisation.ExactRequest
        assertSame(audio.identity, singletonAudio.identity)
        val request: SetupVideoRequest = AutomaticSetupVideo
        val singletonOptions = singletonCompatibility.options(request, ExactSetupAudio(singletonAudio.identity))
        assertTrue(singletonOptions.automatic)
        assertEquals(listOf(identities.first()), singletonOptions.video.map { it.request.identity })
        val singletonVideo = videoDefinition(request, singletonOptions, bindings)
        assertTrue(select(requireNotNull(definitions(audioDefinition, singletonVideo)))[1] is FixedTrackSelection)
        assertSame(AutomaticSetupVideo, request)
        assertNull(select(arrayOf(null, singletonVideo))[0])
    }

    @Test fun actualModernOverridesCanReplaceAnAlreadyQualifiedDefinition() {
        val original = videoGroup(3)
        val equal = TrackGroup(original.id, *Array(original.length) { original.getFormat(it).buildUpon().build() })
        val different = TrackGroup("replacement", *Array(original.length, original::getFormat))
        assertEquals(original, equal)
        assertNotSame(original, equal)
        assertEquals(C.INDEX_UNSET, equal.indexOf(original.getFormat(0)))
        val modern = TrackSelectionParameters.Builder()
            .setOverrideForType(TrackSelectionOverride(original, 1)).build()
        assertArrayEquals(intArrayOf(1), requireNotNull(overridden(original, modern)).tracks)
        val equalOverride = requireNotNull(overridden(equal, modern))
        assertArrayEquals(intArrayOf(1), equalOverride.tracks)
        assertSame(original, equalOverride.group)
        assertArrayEquals(intArrayOf(0, 2), requireNotNull(overridden(different, modern)).tracks)

        val superseding = modern.buildUpon().setOverrideForType(TrackSelectionOverride(different, 2)).build()
        assertArrayEquals(intArrayOf(2), requireNotNull(overridden(different, superseding)).tracks)
        assertArrayEquals(intArrayOf(0, 2), requireNotNull(overridden(original, superseding)).tracks)
        val owned = modern.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
        assertArrayEquals(intArrayOf(0, 2), requireNotNull(overridden(equal, owned)).tracks)
        val disabled = owned.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        assertTrue(C.TRACK_TYPE_VIDEO in disabled.disabledTrackTypes)
    }

    @Test fun declarationEligibilityChecksAllAudioWrappersAndRequiresCompatibility() = runBlocking {
        val positive = master(listOf(low, french, high))
        val negative = master(listOf(low, french.copy(codecs = "avc1.64001f"), high))
        val yes = nativeMaster(positive)
        val no = nativeMaster(negative)
        val declarations = parseHlsManifest(positive, base)
        val good = prepared(positive, declarations, yes)
        val insufficient = prepared(negative, parseHlsManifest(negative, base), no)
        assertTrue(good.supportsChunklessMembers(yes.variantGroups(), yes.audioGroups()))
        assertEquals(1, codecCount(no.variantGroups().first(), C.TRACK_TYPE_AUDIO))
        assertTrue(no.audioGroups().any { codecCount(it, C.TRACK_TYPE_AUDIO) == 0 })
        assertFalse(insufficient.supportsChunklessMembers(no.variantGroups(), no.audioGroups()))

        val compatibility = assessPlaybackCompatibility(positive, declarations, supportedFormats)
        val exact = compatibility.initialAudio() as At2Initialisation.ExactRequest
        assertTrue(compatibility.options(AutomaticSetupVideo, ExactSetupAudio(exact.identity)).automatic)
        assertTrue(yes.variantGroups().all { videoIdentity(good, it) != null })
        assertFalse(SetupCompatibility.Insufficient.options(AutomaticSetupVideo, ExactSetupAudio(exact.identity)).automatic)
    }

    @Test fun preparedMemberReceiverRequiresActualGroupReferenceAndCompleteTypedPeriodKeys() {
        val original = master(listOf(low, french, high), includeIFrame = true)
        val declarations = parseHlsManifest(original, base)
        val parsed = nativeMaster(original)
        val receipt = prepared(original, declarations, parsed)
        val variants = parsed.variantGroups()
        val audios = parsed.audioGroups()
        assertTrue(receipt.supportsChunklessMembers(variants, audios))
        val period = MediaPeriodId(Any())

        // The live child period will supply these TrackGroups and StreamKeys. This test constructs them.
        val first = variants[0].groupKey.format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H264).build()
        val second = variants[2].groupKey.format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H264).build()
        assertEquals(first, second)
        val video = TrackGroup("video", first, second)
        val audio = TrackGroup("audio", audios[0].groupKey.format)
        val equalReplacement = TrackGroup(video.id, second, first)
        assertEquals(video, equalReplacement)
        var keys = listOf(StreamKey(0, 2))
        var selectedGroup: TrackGroup? = null
        var selectedIndex: Int? = null
        val members = PreparedHlsPeriodMembers(receipt, period, TrackGroupArray(video, audio), variants, audios) { selections ->
            val selection = selections.single()
            selectedGroup = selection.trackGroup
            selectedIndex = selection.getIndexInTrackGroup(0)
            keys
        }
        val bound = members.receive(receipt, video, 1) as NativeHlsMemberAssociation.Received
        assertSame(video, selectedGroup)
        assertEquals(1, selectedIndex)
        assertSame(period, bound.periodId)
        assertSame(receipt.material, bound.material)
        assertSame(parsed, bound.master)
        assertSame(variants[2], bound.redundantGroup)
        assertSame(declarations.logicalVideos[1].identity, bound.identity)
        assertEquals("french.m3u8", bound.origins.single().reference.raw)

        val unresolved = NativeHlsMemberAssociation.Unresolved
        assertSame(unresolved, members.receive(receipt, equalReplacement, 1))
        assertSame(unresolved, members.receive(prepared(original, declarations, parsed), video, 1))
        assertSame(unresolved, members.receive(receipt, video, 2))
        assertSame(unresolved, members.receive(receipt, audio, 0))
        keys = emptyList()
        assertSame(unresolved, members.receive(receipt, video, 1))
        keys = listOf(StreamKey(0, 2), StreamKey(0, 2))
        assertSame(unresolved, members.receive(receipt, video, 1))
        keys = listOf(StreamKey(0, 1))
        assertSame(unresolved, members.receive(receipt, video, 1))
        keys = listOf(StreamKey(1, 0))
        val boundAudio = members.receive(receipt, audio, 0) as NativeHlsMemberAssociation.Received
        assertSame(audios.first(), boundAudio.redundantGroup)
        assertSame(declarations.logicalAudio.first().identity, boundAudio.identity)
    }

    @Test fun associationContextIsIndependentOfGroupEqualityAndAllowsQualifiedResourceFallback() {
        val original = master(listOf(low, french, high))
        val declarations = parseHlsManifest(original, base)
        val refreshed = parseHlsManifest(master(listOf(high, french, low)), base, declarations)
        val logical = requireNotNull(declarations.logicalVideos.first().identity)
        assertSame(logical, refreshed.logicalVideos.last().identity)
        val group = videoGroup(1)
        val equal = TrackGroup(group.id, group.getFormat(0).buildUpon().build())
        val resource = Uri.parse("https://fixture-one.apple.com/fixture/low.m3u8")
        val fallback = Uri.parse("https://fixture-two.apple.com/fixture/low.m3u8")
        val changed = Uri.parse("https://fixture-two.apple.com/fixture/different.m3u8")
        val route = HlsRedundantGroup(HlsRedundantGroup.GroupKey(group.getFormat(0), "low"), "one", resource)
        route.put("two", fallback)
        val qualified = Association(group, logical, Any(), Any(), Any(), route.allPlaylistUrls)
        assertTrue(qualified.appliesTo(qualified, route.currentPlaylistUrl))
        route.setCurrentPathwayId("two")
        assertTrue(qualified.appliesTo(qualified, route.currentPlaylistUrl))
        route.put("two", changed)
        assertFalse(qualified.appliesTo(qualified, route.currentPlaylistUrl))
        assertEquals(group, equal)
        assertFalse(qualified.appliesTo(qualified.copy(group = equal, provenance = Any()), resource))
        assertFalse(qualified.appliesTo(qualified.copy(provenance = Any()), resource))
        assertFalse(qualified.appliesTo(qualified.copy(request = Any()), resource))
        assertFalse(qualified.appliesTo(qualified.copy(compatibility = Any()), resource))
        val rebound = qualified.copy(group = equal, provenance = Any())
        assertTrue(rebound.appliesTo(rebound, resource))
        assertSame(logical, rebound.logical)
    }

    @Suppress("DEPRECATION")
    @Test fun productionConstraintsRequireTheCompleteActualGroupAndVerifyNativeApplication() = runBlocking {
        val original = master(listOf(low, french, high))
        val declarations = parseHlsManifest(original, base)
        val native = nativeMaster(original)
        val receipt = prepared(original, declarations, native)
        val variants = native.variantGroups()
        val audios = native.audioGroups()
        val video = TrackGroup("video", *variants.map {
            it.groupKey.format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H264).build()
        }.toTypedArray())
        val audio = audios.mapIndexed { index, group -> TrackGroup("audio-$index", group.groupKey.format) }
        val groups = arrayOf(TrackGroupArray(*audio.toTypedArray()), TrackGroupArray(video))
        val unsupported = RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        val flags = arrayOf(Array(audio.size) { intArrayOf(seamless) }, arrayOf(intArrayOf(seamless, unsupported, seamless)))
        val mixed = intArrayOf(ADAPTIVE_NOT_SUPPORTED, ADAPTIVE_NOT_SUPPORTED)
        val info = MappedTrackInfo::class.java.getDeclaredConstructor(Array<String>::class.java, IntArray::class.java,
            Array<TrackGroupArray>::class.java, IntArray::class.java, Array<Array<IntArray>>::class.java,
            TrackGroupArray::class.java).apply { isAccessible = true }.newInstance(arrayOf("audio", "video"),
            intArrayOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO), groups, mixed, flags, TrackGroupArray.EMPTY)
        val id = MediaPeriodId(Any())
        val period = PreparedHlsPeriodMembers(receipt, id, TrackGroupArray(video, *audio.toTypedArray()), variants, audios, true) { selections ->
            val selection = selections.single()
            val isVideo = selection.trackGroup === video
            val group = if (isVideo) variants[selection.getIndexInTrackGroup(0)]
                else audios[audio.indexOfFirst { it === selection.trackGroup }]
            group.indicesInMultivariantPlaylist.map { StreamKey(if (isVideo) 0 else 1, it) }
        }
        var current = true
        var missing: Int? = null
        fun receive(group: TrackGroup, index: Int) = if (group === video && index == missing) NativeHlsMemberAssociation.Unresolved
            else period.receive(receipt, group, index)
        val compatibility = assessPlaybackCompatibility(original, declarations, supportedFormats)
        val at2 = compatibility.initialAudio() as At2Initialisation.ExactRequest
        val exactAudio = ExactSetupAudio(at2.identity)
        val request = requireNotNull(compatibility.exactSelection(receipt.material, AutomaticSetupVideo, exactAudio))
        val controller = NativeExactSelection(request, { current }, { 0L })
        val params = DefaultTrackSelector.Parameters.Builder().build()
        val definitions = arrayOfNulls<Definition>(2)
        controller.constrain(definitions, info, flags, mixed, params, ::receive) {
            assertSame(audio.first(), definitions[0]?.group)
        }
        assertArrayEquals(intArrayOf(0, 2), definitions[1]?.tracks)
        assertTrue(controller.state.value.automatic)
        assertEquals(0L, controller.state.value.mediaOpensBeforeFirstSelection)
        assertFalse(controller.state.value.applied)
        val selections = select(definitions)
        controller.requireApplication(id, selections, ::receive)
        controller.applied(id, arrayOf(EmptySampleStream(), EmptySampleStream()))
        assertTrue(controller.state.value.applied)
        assertNull(controller.state.value.effectiveVideo)
        fun member(group: TrackGroup, index: Int) = receive(group, index) as NativeHlsMemberAssociation.Received
        val highPlaylist = member(video, 2).playlist
        val lowPlaylist = member(video, 0).playlist
        val audioPlaylist = member(audio.first(), 0).playlist
        assertNull(controller.receiveSamples(MediaPeriodId(Any()), video) { true })
        val videoRead = requireNotNull(controller.receiveSamples(id, video) { true })
        val audioRead = requireNotNull(controller.receiveSamples(id, audio.first()) { true })
        videoRead(highPlaylist, 100L)
        assertEquals(2, controller.state.value.effectiveVideo)
        assertEquals(100L, controller.state.value.effectiveVideoSample?.timeUs)
        videoRead(lowPlaylist, 200L)
        assertEquals(0, controller.state.value.effectiveVideo)
        videoRead(highPlaylist, 300L)
        assertEquals(2, controller.state.value.effectiveVideo)
        videoRead(audioPlaylist, 400L)
        assertNull(controller.state.value.effectiveVideo)
        audioRead(audioPlaylist, 400L)
        assertEquals(0, controller.state.value.effectiveAudio)
        controller.resetSamples(id)
        audioRead(audioPlaylist, 500L)
        assertNull(controller.state.value.effectiveAudio)
        val retainedAudioRead = requireNotNull(controller.receiveSamples(id, audio.first()) { true })
        retainedAudioRead(audioPlaylist, 600L)
        assertEquals(600L, controller.state.value.effectiveAudioSample?.timeUs)
        controller.requireApplication(id, selections, ::receive)
        controller.applied(id, arrayOf(EmptySampleStream(), EmptySampleStream()))
        retainedAudioRead(audioPlaylist, 700L)
        assertNull(controller.state.value.effectiveAudio)
        val replacementAudioRead = requireNotNull(controller.receiveSamples(id, audio.first()) { true })
        replacementAudioRead(audioPlaylist, 800L)
        assertEquals(800L, controller.state.value.effectiveAudioSample?.timeUs)
        controller.releasing(id)
        replacementAudioRead(audioPlaylist, 900L)
        assertNull(controller.state.value.effectiveAudio)
        assertFalse(controller.state.value.applied)
        missing = 2
        assertThrows(ExoPlaybackException::class.java) { controller.constrain(definitions, info, flags, mixed, params, ::receive) }
        assertEquals(ExactSelectionFailure.UNRESOLVED_MEMBER, controller.state.value.failure)
        missing = null
        current = false
        assertThrows(ExoPlaybackException::class.java) { controller.constrain(definitions, info, flags, mixed, params, ::receive) }
        assertEquals(ExactSelectionFailure.STALE_CONTEXT, controller.state.value.failure)
        current = true
        var opened = 2L
        val preparedWithMedia = NativeExactSelection(request, { true }, { opened })
        preparedWithMedia.constrain(definitions, info, flags, mixed, params, ::receive)
        assertEquals(2L, preparedWithMedia.state.value.mediaOpensBeforeFirstSelection)
        opened++
        preparedWithMedia.requireApplication(id, select(definitions), ::receive)
        assertNull(preparedWithMedia.state.value.mediaOpensAtFirstApplication)
        preparedWithMedia.applied(id, arrayOf(EmptySampleStream(), EmptySampleStream()))
        assertEquals(3L, preparedWithMedia.state.value.mediaOpensAtFirstApplication)
        assertTrue(preparedWithMedia.state.value.applied)
        assertNull(preparedWithMedia.state.value.effectiveAudio)
        assertNull(preparedWithMedia.state.value.effectiveVideo)
        opened++
        preparedWithMedia.applied(id, arrayOf(EmptySampleStream(), EmptySampleStream()))
        assertEquals(3L, preparedWithMedia.state.value.mediaOpensAtFirstApplication)

        val retiring = NativeExactSelection(request, { current }, { 0L })
        retiring.constrain(definitions, info, flags, mixed, params, ::receive)
        retiring.requireApplication(id, select(definitions), ::receive)
        current = false
        assertThrows(ExoPlaybackException::class.java) {
            retiring.applied(id, arrayOf(EmptySampleStream(), EmptySampleStream()))
        }
        assertEquals(ExactSelectionFailure.STALE_CONTEXT, retiring.state.value.failure)
        current = true
        assertThrows(ExoPlaybackException::class.java) {
            retiring.constrain(definitions, info, flags, mixed, params, ::receive) { error("Stale context reached default selection") }
        }
        val fresh = NativeExactSelection(request, { current }, { 0L })
        fresh.constrain(definitions, info, flags, mixed, params, ::receive)
        fresh.requireApplication(id, select(definitions), ::receive)
        fresh.applied(id, arrayOf(EmptySampleStream(), EmptySampleStream()))
        var nativeCurrent = true
        val freshVideoRead = requireNotNull(fresh.receiveSamples(id, video) { nativeCurrent })
        freshVideoRead(highPlaylist, 100L)
        assertEquals(2, fresh.state.value.effectiveVideo)
        nativeCurrent = false
        freshVideoRead(highPlaylist, 200L)
        nativeCurrent = true
        freshVideoRead(highPlaylist, 300L)
        assertEquals(ExactSelectionFailure.STALE_CONTEXT, fresh.state.value.failure)
        assertFalse(fresh.state.value.applied)
        assertNull(fresh.state.value.effectiveVideo)
        assertNull(fresh.state.value.effectiveAudio)
        current = true

        val fixed = FixedSetupVideo(requireNotNull(declarations.logicalVideos.last().identity))
        val fixedRequest = requireNotNull(compatibility.exactSelection(receipt.material, fixed, exactAudio))
        val fixedController = NativeExactSelection(fixedRequest, { true }, { 0L })
        fixedController.constrain(definitions, info, flags, mixed, params, ::receive)
        assertSame(video, definitions[1]?.group)
        assertArrayEquals(intArrayOf(2), definitions[1]?.tracks)
        val fixedActual = select(definitions)
        fixedActual[1] = FixedTrackSelection(video, 0)
        assertThrows(ExoPlaybackException::class.java) { fixedController.requireApplication(id, fixedActual, ::receive) }
        assertEquals(ExactSelectionFailure.NATIVE_APPLICATION, fixedController.state.value.failure)
        val conflicting = params.buildUpon().setOverrideForType(TrackSelectionOverride(video, 0)).build()
        assertThrows(ExoPlaybackException::class.java) {
            fixedController.constrain(definitions, info, flags, mixed, conflicting, ::receive)
        }
        assertEquals(ExactSelectionFailure.CONFLICTING_PARAMETERS, fixedController.state.value.failure)
        val disabled = params.buildUpon().setRendererDisabled(1, true).build()
        assertThrows(ExoPlaybackException::class.java) {
            fixedController.constrain(definitions, info, flags, mixed, disabled, ::receive)
        }
        assertEquals(ExactSelectionFailure.CONFLICTING_PARAMETERS, fixedController.state.value.failure)

        val unresolved = assessPlaybackCompatibility(original, declarations) { videos, audios ->
            At2Capabilities(videos.associateWith {
                if (it.peakBitrate == high.bitrate) At2Compatibility.UNKNOWN else At2Compatibility.SUPPORTED
            }, audios.associateWith { At2Compatibility.SUPPORTED })
        }
        assertNull(unresolved.exactSelection(receipt.material, AutomaticSetupVideo, exactAudio))
        val lowRequest = FixedSetupVideo(requireNotNull(declarations.logicalVideos.first().identity))
        assertTrue(unresolved.exactSelection(receipt.material, lowRequest, exactAudio) != null)
        assertNull(compatibility.exactSelection(SetupMaterialEvidence(base, parseHlsManifest(original, base, declarations),
            original), lowRequest, exactAudio))

        val low = requireNotNull(compatibility.exactSelection(receipt.material, lowRequest, exactAudio))
        val switching = NativeExactSelection(low, { true }, { 0L })
        fun applySelection(vararg videoIndices: Int) {
            switching.constrain(definitions, info, flags, mixed, params, ::receive)
            assertArrayEquals(videoIndices, definitions[1]?.tracks)
            val tracks = select(definitions)
            switching.requireApplication(id, tracks, ::receive)
            switching.applied(id, arrayOf(EmptySampleStream(), EmptySampleStream()), tracks)
        }
        applySelection(0)
        assertTrue(switching.confirm(fixedRequest.policy, 0))
        assertFalse(switching.confirm(fixedRequest.policy, 1))
        assertFalse(switching.confirm(request.policy, 0))
        assertEquals(low.policy, switching.selection.value.applied)
        applySelection(2)
        assertEquals(fixedRequest.policy, switching.selection.value.applied)
        assertTrue(switching.confirm(low.policy, 1))
        assertTrue(switching.confirm(request.policy, 2))
        applySelection(0, 2)
        assertEquals(request.policy, switching.selection.value.applied)
        assertTrue(switching.confirm(low.policy, 3))
        applySelection(0)
        assertTrue(switching.confirm(fixedRequest.policy, 4))
        missing = 2
        assertFalse(switching.revalidateAssociation(id, sameLayout = true) { error("Prior policy remains lawful") })
        assertEquals(low.policy, switching.selection.value.keepPrevious)
        switching.constrain(definitions, info, flags, mixed, params, ::receive)
        assertArrayEquals(intArrayOf(0), definitions[1]?.tracks)
        assertEquals(fixedRequest.policy, switching.selection.value.requested)
        assertEquals(low.policy, switching.selection.value.applied)
        assertEquals(low.policy, switching.selection.value.keepPrevious)
        assertFalse(switching.confirm(request.policy, 5))
        assertTrue(switching.confirm(low.policy, 5))
        missing = null
        var invalidations = 0
        assertFalse(switching.revalidateAssociation(id, sameLayout = true) { invalidations++ })
        assertEquals(1, invalidations)
        applySelection(0)
        assertFalse(switching.selection.value.recovery)
        val changedNativeGroup = native.variantGroups().first()
        assertNotSame(variants.first(), changedNativeGroup)
        fun changedProvenance(group: TrackGroup, index: Int): NativeHlsMemberAssociation {
            val old = receive(group, index)
            if (group !== video || index != 0 || old !is NativeHlsMemberAssociation.Received) return old
            return NativeHlsMemberAssociation.Received(old.material, old.master, old.periodId, old.group, old.trackIndex,
                old.identity, changedNativeGroup, old.playlist, old.origins)
        }
        missing = 0
        assertTrue(switching.revalidateAssociation(id, sameLayout = true) { invalidations++ })
        assertEquals(2, invalidations)
        assertThrows(ExoPlaybackException::class.java) { applySelection(0) }
        missing = null
        applySelection(0)
        assertThrows(ExoPlaybackException::class.java) {
            switching.constrain(definitions, info, flags, mixed, params, ::changedProvenance)
        }
        assertEquals(ExactSelectionFailure.NATIVE_APPLICATION, switching.state.value.failure)

        val singleton = assessPlaybackCompatibility(original, declarations) { videos, audios ->
            At2Capabilities(videos.associateWith {
                if (it.peakBitrate == high.bitrate) At2Compatibility.INCOMPATIBLE else At2Compatibility.SUPPORTED
            }, audios.associateWith { At2Compatibility.SUPPORTED })
        }
        val singletonRequest = requireNotNull(singleton.exactSelection(receipt.material, AutomaticSetupVideo, exactAudio))
        val singletonController = NativeExactSelection(singletonRequest, { true }, { 0L })
        singletonController.constrain(definitions, info, flags, mixed, params, ::receive)
        assertTrue(singletonController.state.value.automatic)
        assertTrue(select(definitions)[1] is FixedTrackSelection)
        assertArrayEquals(intArrayOf(0), definitions[1]?.tracks)
    }

    @Test fun steeredRedundantDeclarationsAndMixedAudioAliasesReachTheSameAt2Relation() = runBlocking {
        val original = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-CONTENT-STEERING:SERVER-URI=\"https://fixture-one.apple.com/steering\",PATHWAY-ID=\"one\"")
            for ((pathway, offset) in listOf("one" to 0, "two" to 1)) {
                val host = "https://fixture-$pathway.apple.com/fixture/"
                appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"main-$pathway\",NAME=\"Original\",LANGUAGE=\"en\"," +
                    "SAMPLE-RATE=48000,CHANNELS=\"2\",STABLE-RENDITION-ID=\"main-audio\"," +
                    "CHARACTERISTICS=\"public.original-content\",URI=\"${host}audio.m3u8\"")
                appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"alt-$pathway\",NAME=\"Alternative\",LANGUAGE=\"en\"," +
                    "SAMPLE-RATE=48000,CHANNELS=\"6\",STABLE-RENDITION-ID=\"alt-audio\"," +
                    "DEFAULT=YES,URI=\"${host}alternate.m3u8\"")
                for ((group, codec) in listOf("main" to "mp4a.40.2", "alt" to "ac-3")) {
                    appendLine("#EXT-X-STREAM-INF:BANDWIDTH=900000,AVERAGE-BANDWIDTH=${600_000 + offset}," +
                        "CODECS=\"avc1.64001f,$codec\",RESOLUTION=1280x720,FRAME-RATE=30,VIDEO-RANGE=SDR," +
                        "STABLE-VARIANT-ID=\"low\",AUDIO=\"$group-$pathway\",PATHWAY-ID=\"$pathway\"")
                    appendLine("${host}video.m3u8")
                }
            }
        }
        val declarations = parseHlsManifest(original, base)
        val material = SetupMaterialEvidence(base, declarations, original)
        val compatibility = assessPlaybackCompatibility(original, declarations, supportedFormats)
        val audio = ExactSetupAudio((compatibility.initialAudio() as At2Initialisation.ExactRequest).identity)
        val video = requireNotNull(declarations.logicalVideos.single().identity)
        val request = requireNotNull(compatibility.exactSelection(material, AutomaticSetupVideo, audio))
        assertSame(AutomaticSetupVideo, request.video)
        assertEquals(setOf(video), request.videoIdentities)
        assertEquals(listOf(600_000uL, 600_000uL, 600_001uL, 600_001uL),
            declarations.variants.map { it.averageBandwidth.value })
        val videoRefs = declarations.variants.chunked(2).map { rows -> rows.map { it.uri } }
        val audioRefs = declarations.logicalAudio.single { it.identity === audio.identity }.declarations.map { it.uri }
        assertTrue(request.supports(video, videoRefs, audioRefs, videoRefs[0], audioRefs[0]))
        assertFalse(request.supports(video, videoRefs, audioRefs, videoRefs[0], audioRefs[1]))
        assertFalse(request.supports(video, videoRefs, audioRefs.take(1), videoRefs[0], audioRefs[0]))
        val absentNativeAudio = requireNotNull(declarations.logicalAudio.single { track ->
            track.declarations.any { it.stableId.value == "alt-audio" }
        }.identity)
        assertNull(compatibility.exactSelection(material, AutomaticSetupVideo, ExactSetupAudio(absentNativeAudio)))
    }

    @Test fun missingAudioRateRequiresCoverageOfEveryCodecRate() {
        val dolby = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setCodecs("ac-3").setChannelCount(6).build()
        val checked = mutableSetOf<Int>()
        val supported = assessAudioRate(dolby, At2Compatibility.SUPPORTED, false) { candidate ->
            assertEquals(dolby, candidate.buildUpon().setSampleRate(Format.NO_VALUE).build())
            checked.add(candidate.sampleRate)
        }
        assertEquals(At2Compatibility.SUPPORTED, supported)
        assertEquals(setOf(48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000), checked)
        assertEquals(Format.NO_VALUE, dolby.sampleRate)
        assertEquals(At2Compatibility.UNKNOWN,
            assessAudioRate(dolby, At2Compatibility.SUPPORTED, true) { it.sampleRate != 22_050 })
        val aac = dolby.buildUpon().setSampleMimeType(MimeTypes.AUDIO_AAC).setCodecs("mp4a.40.2").setChannelCount(2).build()
        assertEquals(At2Compatibility.UNKNOWN,
            assessAudioRate(aac, At2Compatibility.SUPPORTED, true) { error("AAC rate is still unresolved") })
        assertEquals(At2Compatibility.SUPPORTED,
            assessAudioRate(aac.buildUpon().setSampleRate(44_100).build(), At2Compatibility.SUPPORTED, true) {
                error("A declared rate requires no range of queries")
            })
    }

    @Test fun uniqueVariantWitnessesPreserveBothAudioGroupsUnderNativeSteering() {
        val original = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-CONTENT-STEERING:SERVER-URI=\"https://fixture-one.apple.com/steering\",PATHWAY-ID=\"one\"")
            for (pathway in listOf("one", "two")) {
                val host = "https://fixture-$pathway.apple.com/fixture"
                appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aac-$pathway\",NAME=\"AAC\",LANGUAGE=\"en\"," +
                    "CHANNELS=\"2\",STABLE-RENDITION-ID=\"aac-audio\",URI=\"$host/aac.m3u8\"")
                appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"dolby-$pathway\",NAME=\"AC-3\",LANGUAGE=\"en\"," +
                    "CHANNELS=\"6\",STABLE-RENDITION-ID=\"dolby-audio\",URI=\"$host/ac3.m3u8\"")
                for (level in 1..2) for ((group, codec) in listOf("aac" to "mp4a.40.2", "dolby" to "ac-3")) {
                    appendLine("#EXT-X-STREAM-INF:BANDWIDTH=${600_000 * level},CODECS=\"avc1.64001f,$codec\"," +
                        "RESOLUTION=1280x720,FRAME-RATE=30,VIDEO-RANGE=SDR,STABLE-VARIANT-ID=\"v$level\"," +
                        "AUDIO=\"$group-$pathway\",PATHWAY-ID=\"$pathway\"")
                    appendLine("$host/video-$level.m3u8")
                }
            }
        }
        val declarations = parseHlsManifest(original, base)
        val material = SetupMaterialEvidence(base, declarations, original)
        val native = nativeMaster(original)
        val adapted = preserveSteeringAudioGroups(material, native, native)
        assertEquals(native.variants.map { it.url }, adapted.variants.map { it.url })
        assertEquals(native.variants.map { it.format }, adapted.variants.map { it.format })
        val receipt = prepared(original, declarations, native, adapted)
        assertTrue(adapted.variants.indices.all { receipt.variantOriginWithAliases(StreamKey(0, it))?.declarations?.size == 2 })
        assertEquals(2, adapted.variantGroups().size)
        val audio = adapted.audioGroups()
        assertEquals(setOf(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_AC3), audio.map { it.groupKey.format.sampleMimeType }.toSet())
        assertTrue(audio.all { group -> group.allPathwayIds == setOf("one", "two") &&
            group.indicesInMultivariantPlaylist.all { receipt.audioOrigin(StreamKey(1, it)) != null } })
    }

    @Test fun leadingTrickPlayDeclarationDoesNotRefuseOrdinaryPairs() = runBlocking {
        val original = master(listOf(low, high)).replaceFirst("#EXTM3U\n", "#EXTM3U\n" +
            "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=220000,CODECS=\"avc1.64001f\",RESOLUTION=1280x720,URI=\"trick.m3u8\"\n")
        val declarations = parseHlsManifest(original, base)
        assertEquals(0, codecCount(nativeMaster(original).variantGroups().first(), C.TRACK_TYPE_AUDIO))
        val compatibility = assessPlaybackCompatibility(original, declarations, supportedFormats)
        val audio = ExactSetupAudio((compatibility.initialAudio() as At2Initialisation.ExactRequest).identity)
        val material = SetupMaterialEvidence(base, declarations, original)
        val selection = requireNotNull(compatibility.exactSelection(material, AutomaticSetupVideo, audio))
        assertEquals(declarations.logicalVideos.map { it.identity }.toSet(), selection.videoIdentities)
    }

    @Test fun declaredPqSuppliesTransferWithoutInferringAColourSpace() = runBlocking {
        val original = master(listOf(low.copy(codecs = "hvc1.2.20000000.L123.B0,mp4a.40.2")))
            .replace("VIDEO-RANGE=SDR", "VIDEO-RANGE=PQ")
        val declarations = parseHlsManifest(original, base)
        val compatibility = assessPlaybackCompatibility(original, declarations) { video, audio ->
            val colour = requireNotNull(video.single().colorInfo)
            assertEquals(C.COLOR_TRANSFER_ST2084, colour.colorTransfer)
            assertEquals(Format.NO_VALUE, colour.colorSpace)
            supportedFormats.assess(video, audio)
        }
        assertTrue(compatibility.initialAudio() is At2Initialisation.ExactRequest)
    }

    @Test fun nativeJocAliasPreservesTheOriginalAudioAssociationAndUnknownRate() = runBlocking {
        val original = master(listOf(low.copy(codecs = "avc1.64001f,ec-3")))
            .replace("SAMPLE-RATE=48000,CHANNELS=\"2\"", "CHANNELS=\"16/JOC\"")
        val declarations = parseHlsManifest(original, base)
        val compatibility = assessPlaybackCompatibility(original, declarations) { video, audio ->
            val format = audio.single()
            assertEquals(MimeTypes.AUDIO_E_AC3_JOC, format.sampleMimeType)
            assertEquals("ec+3", format.codecs)
            assertEquals(Format.NO_VALUE, format.sampleRate)
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED }, mapOf(format to At2Compatibility.UNKNOWN))
        }
        val selected = compatibility.initialAudio() as At2Initialisation.ExactRequest
        assertSame(declarations.logicalAudio.single().identity, selected.identity)
        val options = compatibility.options(AutomaticSetupVideo, ExactSetupAudio(selected.identity))
        assertEquals(At2Format.ATMOS, options.audio.single().format)
        assertEquals(SetupMediaValidity.AUDIO_CAPABILITY_UNESTABLISHED, options.validity)
        val material = SetupMaterialEvidence(base, declarations, original)
        assertTrue(compatibility.exactSelection(material, AutomaticSetupVideo, options.audio.single().request) != null)
    }

    private fun nativeMaster(text: String): HlsMultivariantPlaylist = DefaultHlsPlaylistParserFactory()
        .createPlaylistParser().parse(Uri.parse(base.toString()), text.byteInputStream()) as HlsMultivariantPlaylist

    private fun withVariants(master: HlsMultivariantPlaylist, variants: List<HlsMultivariantPlaylist.Variant>) =
        HlsMultivariantPlaylist(master.baseUri, master.tags, variants, master.videos, master.audios, master.subtitles,
            master.closedCaptions, master.muxedAudioFormat, master.muxedCaptionFormats, master.hasIndependentSegments,
            master.variableDefinitions, master.sessionKeyDrmInitData, master.contentSteeringInfo)

    private fun HlsMultivariantPlaylist.variantGroups() = HlsRedundantGroup.Factory(this).createVariantRedundantGroupList()

    private fun HlsMultivariantPlaylist.audioGroups() =
        HlsRedundantGroup.Factory(this).createRenditionRedundantGroupList(HlsRedundantGroup.AUDIO_RENDITION)

    private fun prepared(text: String, declarations: HlsManifest, original: HlsMultivariantPlaylist,
        adapted: HlsMultivariantPlaylist = original) = requireNotNull(
        PreparedHlsMaster.receive(SetupMaterialEvidence(base, declarations, text), text, original, adapted),
    )

    private fun videoIdentity(master: PreparedHlsMaster, member: HlsRedundantGroup): HlsLogicalIdentity? =
        member.indicesInMultivariantPlaylist.map { master.variantOrigin(StreamKey(0, it))?.identity ?: return null }
            .distinct().singleOrNull()

    private fun audioIdentity(master: PreparedHlsMaster, member: HlsRedundantGroup) =
        master.audioOrigin(StreamKey(1, member.indicesInMultivariantPlaylist.single()))?.identity

    private fun videoGroup(size: Int) = TrackGroup("video", *Array(size) { index ->
        Format.Builder().setId("video-$index").setSampleMimeType(MimeTypes.VIDEO_H264)
            .setAverageBitrate((index + 1) * 100_000).build()
    })

    private fun mappedVideo(group: TrackGroup, flags: IntArray, mixedMime: Int = ADAPTIVE_NOT_SUPPORTED): MappedTrackInfo =
        MappedTrackInfo::class.java.getDeclaredConstructor(Array<String>::class.java, IntArray::class.java,
            Array<TrackGroupArray>::class.java, IntArray::class.java, Array<Array<IntArray>>::class.java,
            TrackGroupArray::class.java).apply { isAccessible = true }.newInstance(arrayOf("video"),
            intArrayOf(C.TRACK_TYPE_VIDEO), arrayOf(TrackGroupArray(group)), intArrayOf(mixedMime),
            arrayOf(arrayOf(flags)), TrackGroupArray.EMPTY)

    private fun actualAdaptation(mapped: MappedTrackInfo, group: Int, indices: IntArray, mixedMime: Int): Int {
        val trackGroup = mapped.getTrackGroups(0).get(group)
        val reported = indices.minOf { RendererCapabilities.getAdaptiveSupport(mapped.getCapabilities(0, group, it)) }
        val mimeTypes = indices.map { trackGroup.getFormat(it).sampleMimeType }.distinct()
        return if (mimeTypes.size > 1) minOf(reported, mixedMime) else reported
    }

    private fun completeDefinition(members: List<Pair<TrackGroup, Int>>): Definition? {
        val group = members.firstOrNull()?.first ?: return null
        return if (members.all { it.first === group }) Definition(group, *members.map { it.second }.toIntArray()) else null
    }

    private fun videoDefinition(request: SetupVideoRequest, options: SetupMediaOptions,
        bindings: Map<HlsLogicalIdentity, Pair<TrackGroup, Int>>): Definition? {
        if (options.validity != SetupMediaValidity.SUPPORTED) return null
        val candidates = when (request) {
            AutomaticSetupVideo -> options.video
            is FixedSetupVideo -> options.video.filter { it.request == request }
        }
        return completeDefinition(candidates.map { bindings[it.request.identity] ?: return null })
    }

    private fun definitions(audio: Definition?, video: Definition?): Array<Definition?>? =
        if (audio == null || video == null || audio.tracks.isEmpty() || video.tracks.isEmpty()) null else arrayOf(audio, video)

    private fun select(definitions: Array<Definition?>) = AdaptiveTrackSelection.Factory()
        .createTrackSelections(definitions, BandwidthMeter.NO_OP, MediaPeriodId(Any()), Timeline.EMPTY)

    private fun overridden(group: TrackGroup, parameters: TrackSelectionParameters): Definition? {
        val definitions = arrayOf<Definition?>(Definition(group, 0, 2))
        DefaultTrackSelector::class.java.getDeclaredMethod("applyTrackSelectionOverrides", MappedTrackInfo::class.java,
            TrackSelectionParameters::class.java, Array<Definition>::class.java).apply { isAccessible = true }
            .invoke(null, mappedVideo(group, IntArray(group.length) { seamless }), parameters, definitions)
        return definitions[0]
    }

    private fun codecCount(group: HlsRedundantGroup, type: Int) = Util.getCodecCountOfType(group.groupKey.format.codecs, type)

    private data class Association(val group: TrackGroup, val logical: HlsLogicalIdentity, val provenance: Any,
        val request: Any, val compatibility: Any, val resources: Set<Uri>) {
        fun appliesTo(current: Association, resource: Uri) = group === current.group && logical === current.logical &&
            provenance === current.provenance && request === current.request && compatibility === current.compatibility &&
            resource in resources && resource in current.resources
    }

    private data class Variant(val id: String, val path: String, val group: String, val bitrate: Int,
        val codecs: String = "avc1.64001f,mp4a.40.2")

    // Uses the same independently addressed AAC and SDR declarations as the existing Setup AT2 scenarios.
    private fun master(variants: List<Variant>, includeIFrame: Boolean = false, mainAudioPath: String = "main-audio.m3u8") = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"main\",NAME=\"Original\",LANGUAGE=\"en-GB\",DEFAULT=YES,AUTOSELECT=YES," +
            "SAMPLE-RATE=48000,CHANNELS=\"2\",STABLE-RENDITION-ID=\"main-audio\",CHARACTERISTICS=\"public.original-content\",URI=\"$mainAudioPath\"")
        if (variants.any { it.group == "french" }) {
            appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"french\",NAME=\"French\",LANGUAGE=\"fr-CA\",DEFAULT=YES,AUTOSELECT=YES," +
                "SAMPLE-RATE=48000,CHANNELS=\"2\",STABLE-RENDITION-ID=\"french-audio\",URI=\"french-audio.m3u8\"")
        }
        variants.forEachIndexed { index, variant ->
            if (includeIFrame && index == 1) {
                appendLine("#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=220000,CODECS=\"avc1.64001f\",URI=\"trick.m3u8\"")
            }
            appendLine("#EXT-X-STREAM-INF:BANDWIDTH=${variant.bitrate},CODECS=\"${variant.codecs}\",RESOLUTION=1280x720," +
                "FRAME-RATE=30,VIDEO-RANGE=SDR,STABLE-VARIANT-ID=\"${variant.id}\",AUDIO=\"${variant.group}\"")
            appendLine(variant.path)
        }
    }

    private companion object {
        // Synthetic declarations use the suffix required by PD-02. No request is made.
        val base = "https://fixture-one.apple.com/fixture/master.m3u8".toHttpUrl()
        val low = Variant("low", "low.m3u8", "main", 900_000)
        val high = Variant("high", "high.m3u8", "main", 1_700_000)
        val french = Variant("french", "french.m3u8", "french", 900_000)
        val seamless = RendererCapabilities.create(C.FORMAT_HANDLED, ADAPTIVE_SEAMLESS, TUNNELING_NOT_SUPPORTED)
        val supportedFormats = At2CapabilityAssessment { video, audio ->
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED }, audio.associateWith { At2Compatibility.SUPPORTED })
        }
    }
}
