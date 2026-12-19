package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.HistoryRecord
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.ReplayLimit
import io.github.aud_sin.presto.tv.measurement.SavedReplay
import io.github.aud_sin.presto.tv.network.NetworkSnapshot
import io.github.aud_sin.presto.tv.network.PhysicalNetwork

internal sealed interface HistoryReplay {
    sealed interface Ready : HistoryReplay {
        fun connection(snapshot: NetworkSnapshot): PhysicalNetwork?

        data class Ordinary(val configuration: BenchmarkConfiguration, val transport: PhysicalPreference) : Ready {
            override fun connection(snapshot: NetworkSnapshot) = transport.uniqueConnection(snapshot.physical, PhysicalNetwork::transport)
        }

        data class Controlled(val saved: SavedReplay.Ready) : Ready {
            override fun connection(snapshot: NetworkSnapshot) = snapshot.recordedNetwork(saved.route)
        }
    }

    data class Unavailable(val limit: ReplayLimit) : HistoryReplay
}

internal fun <T> PhysicalPreference.uniqueConnection(available: List<T>, transportOf: (T) -> String): T? =
    available.singleOrNull { transportOf(it) == transport }

internal fun HistoryRecord.replay(catalogues: Catalogues?): HistoryReplay? {
    val report = result ?: return null
    if (!report.isOrdinary) return when (val replay = report.replay(catalogues)) {
        is SavedReplay.Ready -> HistoryReplay.Ready.Controlled(replay)
        is SavedReplay.Unavailable -> HistoryReplay.Unavailable(replay.limit)
    }
    val original = ordinaryConfiguration ?: return HistoryReplay.Unavailable(ReplayLimit.ORDINARY_SELECTION)
    if (catalogues == null) return HistoryReplay.Unavailable(ReplayLimit.PROFILES)
    val configuration = BenchmarkConfiguration.restoreExact(original)
        ?: return HistoryReplay.Unavailable(ReplayLimit.SETTINGS)
    if (configuration.unavailableProgramme(catalogues) != null) return HistoryReplay.Unavailable(ReplayLimit.PROGRAMME)
    val limit = report.ordinaryReplayLimit(configuration.settings(), configuration.resolveDns(catalogues, history = true))
    if (limit != null) return HistoryReplay.Unavailable(limit)
    if (!configuration.canStart(catalogues, history = true)) return HistoryReplay.Unavailable(ReplayLimit.SETTINGS)
    val transport = PhysicalPreference.entries.singleOrNull {
        report.route?.startsWith("selected_android_network · ${it.transport} · network ") == true
    } ?: return HistoryReplay.Unavailable(ReplayLimit.NETWORK)
    if (configuration.network != null && configuration.network != transport) {
        return HistoryReplay.Unavailable(ReplayLimit.NETWORK)
    }
    return HistoryReplay.Ready.Ordinary(configuration, transport)
}
