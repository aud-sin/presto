package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsResolution
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.FixedSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoOption
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackChoiceLabelsTest {
    @Test fun subtitleLabelsUseDeclaredScriptAndRegionWithStableMandarinNames() {
        val labels = listOf(
            Triple("CMN-hans", "简体中文", "Chinese (Simplified)"),
            Triple("zh-Hant", "繁體中文", "Chinese (Traditional)"),
            Triple("cmn", "普通话", "Mandarin"),
            Triple("zh", "中文", "Chinese"),
            Triple("en-gb", "英语（英国）", "English (UK)"),
            Triple("zh-GB", "中文（英国）", "Chinese (United Kingdom)"),
        )
        for ((tag, chinese, english) in labels) {
            assertEquals(chinese, subtitleLanguageName(tag, Locale.SIMPLIFIED_CHINESE))
            assertEquals(english, subtitleLanguageName(tag, Locale.UK))
        }
    }

    @Test fun qualityOrderUsesStructuredValuesAndKeepsEqualOptionsStableAndJointChoicesDistinct() {
        fun option(height: Int?, range: SetupVideoRange, rate: ULong?) =
            SetupVideoOption(FixedSetupVideo(HlsLogicalIdentity()), height?.let { HlsResolution(3840, it) },
                range, rate, null, null, null)
        val hdr = option(2160, SetupVideoRange.HDR10, 100uL)
        val lower = option(1606, SetupVideoRange.DOLBY_VISION, 200uL)
        val dv = option(2160, SetupVideoRange.DOLBY_VISION, 20uL)
        val tie = option(2160, SetupVideoRange.DOLBY_VISION, 20uL)
        val unknownRate = option(2160, SetupVideoRange.DOLBY_VISION, null)
        val unknownResolution = option(null, SetupVideoRange.DOLBY_VISION, 400uL)
        val options = listOf(lower, unknownRate, tie, unknownResolution, hdr, dv)
        assertEquals(listOf(tie, dv, unknownRate, hdr, lower, unknownResolution), options.sortedWith(videoQualityOrder))

        val audio = ExactSetupAudio(HlsLogicalIdentity())
        val otherAudio = ExactSetupAudio(HlsLogicalIdentity())
        val requested = PlaybackMediaPolicy(lower.request, audio)
        val direct = PlaybackMediaPolicy(dv.request, audio)
        val joint = PlaybackMediaPolicy(tie.request, otherAudio)
        val automatic = PlaybackMediaPolicy(AutomaticSetupVideo, otherAudio)
        val choices = RuntimeSelection(requested, available = linkedSetOf(joint, requested, automatic, direct))
        assertEquals(listOf(automatic, direct, requested, joint), choices.choices(PlaybackCircleIcon.VIDEO) { policy ->
            options.firstOrNull { it.request == policy.video }
        })
    }
}
