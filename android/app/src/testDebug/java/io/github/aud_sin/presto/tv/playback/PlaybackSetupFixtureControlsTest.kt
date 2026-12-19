package io.github.aud_sin.presto.tv.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSetupFixtureControlsTest {
    @Test fun forwardedFixtureInputsReachTheCheckpointThroughTheSameTypedKeys() {
        val source = PlaybackSetupFixtureControls.read(
            getString = { name -> if (name == "empty_programme") "fixture.programme" else null },
            getInt = { name, fallback -> if (name == "preparation_delay_ms") 5_000 else fallback },
        )
        val forwarded = mutableMapOf<String, Any>()
        source.write(
            putString = { name, value -> forwarded[name] = value },
            putInt = { name, value -> forwarded[name] = value },
        )
        assertEquals(mapOf("empty_programme" to "fixture.programme", "preparation_delay_ms" to 5_000), forwarded)
        val checkpoint = PlaybackSetupFixtureControls.read(
            getString = { name -> forwarded[name] as? String },
            getInt = { name, fallback -> forwarded[name] as? Int ?: fallback },
        )
        assertEquals(source, checkpoint)
    }

    @Test fun defaultAndOutOfRangeDelaysRemainBounded() {
        assertEquals(PlaybackSetupFixtureControls(null, 0), PlaybackSetupFixtureControls.read({ null }, { _, default -> default }))
        assertEquals(0, PlaybackSetupFixtureControls.read({ null }, { _, _ -> -1 }).preparationDelayMs)
        assertEquals(5_000, PlaybackSetupFixtureControls.read({ null }, { _, _ -> 60_000 }).preparationDelayMs)
    }
}
