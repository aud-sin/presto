package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.setup.AutomaticPlaybackNetwork
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.SetupConfiguration
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.ui.PlaybackSetupHost
import kotlinx.coroutines.yield

/** Serialised on the Setup owner thread. A claimed handoff is consumed even if interrupted. */
internal class ControlledPlaybackHandoff {
    private var claimed = false

    suspend fun <M : Any, T> start(
        host: PlaybackSetupHost,
        expected: SetupConfiguration,
        authorised: ControlledPlaybackAuthority,
        qualified: () -> Boolean,
        depart: () -> Boolean,
        receiveMeter: suspend (() -> Boolean) -> M?,
        create: (SetupMaterialEvidence, M) -> T,
    ): T? {
        if (claimed || expected.material?.identity != authorised.identity ||
            expected.networkRequest.network != AutomaticPlaybackNetwork || !authorised.dns.accepts(expected.networkRequest.dns) ||
            expected.videoRequest != AutomaticSetupVideo || expected.audioRequest != null || !qualified()) return null
        val evidence = host.receivePreparedMaterial(expected) ?: return null
        claimed = true
        // Let pending host and Network events run before sending demand to the native Executor.
        yield()
        val stillQualified = { qualified() && host.receivePreparedMaterial(expected) === evidence }
        if (!stillQualified()) return null
        val meter = receiveMeter(stillQualified) ?: return null
        if (!depart()) return null
        return create(evidence, meter)
    }
}
