package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.BenchmarkProgress
import io.github.aud_sin.presto.tv.measurement.BenchmarkResult
import io.github.aud_sin.presto.tv.measurement.BenchmarkStage
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsBootstrap
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.MediaWork
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.ResolverStatistics
import io.github.aud_sin.presto.tv.measurement.RoundResult
import io.github.aud_sin.presto.tv.measurement.SavedBenchmark
import io.github.aud_sin.presto.tv.measurement.SavedRound
import io.github.aud_sin.presto.tv.measurement.optionalString
import io.github.aud_sin.presto.tv.measurement.parseAddress
import java.text.NumberFormat
import java.util.Locale

internal data class ComparisonDifference(val onTimePoints: Double?, val successPoints: Double?, val mbps: Double?)

internal fun BenchmarkProgress.determinateWork(): MediaWork? =
    media?.takeIf { stage == BenchmarkStage.MEDIA && it.total > 0 && it.completed in 0..it.total }

internal data class ResultRowFocus(val group: String, val family: Int, val profile: String)

internal data class BenchmarkComparison(
    val group: String,
    val family: Int,
    val rows: List<ResolverStatistics>,
    val rounds: List<RoundResult>,
    val expectedRounds: Int?,
    val mode: BenchmarkMode?,
    val savedRounds: List<SavedRound> = emptyList(),
) {
    val rankedCount get() = rows.count { it.rank != null }
    val tiedFirst get() = rows.count { it.rank == 1 } > 1
    val incomplete get() = expectedRounds?.let { expected ->
        rounds.count { it.comparable } + savedRounds.count { it.comparable(family) } < expected
    } == true || rankedCount < rows.size
    val bestProfile get() = rows.singleOrNull { it.rank == 1 }?.profile
    val leaders get() = rows.filter { it.rank == 1 }

    fun rowFocus(row: ResolverStatistics) = ResultRowFocus(group, family, row.profile)

    fun difference(row: ResolverStatistics): ComparisonDifference? {
        val baseline = rows.firstOrNull { it.profile == CurrentNetworkDns.id && it.comparisonRounds > 0 } ?: return null
        if (row.profile == baseline.profile || row.comparisonRounds == 0) return null
        fun difference(value: Double?, reference: Double?) = if (value == null || reference == null) null else value - reference
        return ComparisonDifference(
            if (mode == BenchmarkMode.STANDARD) difference(row.onTimeRate, baseline.onTimeRate)?.times(100) else null,
            difference(row.successRate, baseline.successRate)?.times(100),
            difference(row.endToEndMbps.median, baseline.endToEndMbps.median),
        ).takeIf { it.onTimePoints != null || it.successPoints != null || it.mbps != null }
    }
}

internal fun BenchmarkResult.comparisons(): List<BenchmarkComparison> = groupRankings.flatMap { (group, families) ->
    families.map { (family, rows) ->
        BenchmarkComparison(group, family, rows, rounds.filter { it.group == group && it.family == family },
            settings.rounds, settings.mode)
    }
}

internal class ResultPresentation private constructor(
    val live: BenchmarkResult?,
    val saved: SavedBenchmark?,
    val profiles: List<DnsSelection>,
    val comparisons: List<BenchmarkComparison>,
    private val catalogues: Catalogues?,
) {
    val mode get() = live?.settings?.mode ?: saved?.mode
    val bytes get() = live?.budget?.bytesReceived ?: saved?.bytes
    val attempts get() = live?.budget?.requestsUsed ?: saved?.attempts

    fun profile(id: String) = profiles.firstOrNull { it.id == id }

    fun materialTitles(simplifiedChinese: Boolean, comparison: BenchmarkComparison? = null): List<String> {
        val catalogue = catalogues?.programmeCatalogue
        val liveRounds = comparison?.rounds ?: live?.rounds.orEmpty()
        val savedRounds = comparison?.savedRounds ?: saved?.rounds.orEmpty()
        val liveTitles = liveRounds.mapNotNull { round ->
            round.asset?.programme?.let { programme ->
                catalogue?.displayTitle(programme.id, simplifiedChinese, programme.title)
                    ?: programme.displayTitle(simplifiedChinese)
            }
        }
        val savedTitles = savedRounds.mapNotNull { round ->
            val id = round.asset?.optionalString("catalogue_id")
            val title = round.asset?.optionalString("programme")
            catalogue?.displayTitle(id, simplifiedChinese, title) ?: title ?: id
        }
        return (liveTitles + savedTitles).distinct()
    }

    constructor(result: BenchmarkResult, catalogues: Catalogues? = null) :
        this(result, null, result.profiles, result.comparisons(), catalogues)

    constructor(result: SavedBenchmark, catalogues: Catalogues?) : this(
        null, result, result.profiles.mapNotNull { saved ->
            if (saved.id == CurrentNetworkDns.id) CurrentNetworkDns
            else {
                val protocol = DnsProtocol.entries.firstOrNull { it.name.lowercase() == saved.protocol }
                val address = saved.address?.let(::parseAddress)
                val service = catalogues?.resolvers?.firstOrNull { it.id == saved.resolver }
                val family = saved.id.substringAfterLast('/').toIntOrNull()?.takeIf { it == 4 || it == 6 }
                if (protocol == null || family == null) null
                else if (address != null) ResolverProfile(saved.resolver, service?.name ?: saved.resolver,
                    address, protocol, saved.endpoint, simplifiedChineseName = service?.simplifiedChineseName)
                    .takeIf { it.id == saved.id }
                else if (saved.bootstrapStrategy == "dynamic" && saved.endpoint != null) ResolverProfile(
                    saved.resolver, service?.name ?: saved.resolver, null, protocol, saved.endpoint, family,
                    DnsBootstrap.Dynamic, service?.simplifiedChineseName,
                ).takeIf { it.id == saved.id }
                else null
            }
        }, result.comparisons.map { comparison ->
            BenchmarkComparison(comparison.group, comparison.family, comparison.rows, emptyList(), result.expectedRounds,
                result.mode, result.rounds.filter { it.group == comparison.group })
        }, catalogues,
    )
}

internal data class DecimalAmount(val number: Double, val unit: String)

internal fun decimalBytes(bytes: Long): DecimalAmount = when {
    bytes >= 1_000_000_000 -> DecimalAmount(bytes / 1_000_000_000.0, "GB")
    bytes >= 1_000_000 -> DecimalAmount(bytes / 1_000_000.0, "MB")
    bytes >= 1_000 -> DecimalAmount(bytes / 1_000.0, "KB")
    else -> DecimalAmount(bytes.toDouble(), "B")
}

internal class BenchmarkNumbers(locale: Locale) {
    private val format = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
    private val duration = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 3 }
    private val rates = NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }

    fun number(value: Number) = format.format(value)
    fun seconds(milliseconds: Int) = duration.format(milliseconds / 1_000.0)
    fun signed(value: Double) = if (value > 0) "+${number(value)}" else number(value)
    fun percent(value: Double) = rates.format(value)
    fun bytes(value: Long): String = decimalBytes(value).let { "${number(it.number)} ${it.unit}" }
}
