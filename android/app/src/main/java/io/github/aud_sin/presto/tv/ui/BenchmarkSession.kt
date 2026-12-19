package io.github.aud_sin.presto.tv.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.aud_sin.presto.tv.measurement.AssetIdentity
import io.github.aud_sin.presto.tv.measurement.BenchmarkResult
import io.github.aud_sin.presto.tv.measurement.PreviewChoice
import io.github.aud_sin.presto.tv.measurement.ResolvedPlan
import io.github.aud_sin.presto.tv.measurement.ResolverStatistics
import io.github.aud_sin.presto.tv.network.PhysicalNetwork
import java.io.File

internal enum class BenchmarkPageId {
    CONFIGURATION, DNS, NETWORK, ADVANCED, PROFILES, PROGRAMME, PREVIEW, QUALITY, MEDIA,
    PARAMETERS, ROUNDS, SEGMENTS, ORDER, PACE, PLANS, PLAN_SUMMARY, DEVELOPMENT, RUNNING, RESULTS, DETAILS, TECHNICAL,
}

internal enum class BenchmarkBack { ANDROID, PARENT, CONFIRM_CANCEL, CONFIGURATION }

internal fun BenchmarkPageId.backAction() = when (this) {
    BenchmarkPageId.CONFIGURATION -> BenchmarkBack.ANDROID
    BenchmarkPageId.RUNNING -> BenchmarkBack.CONFIRM_CANCEL
    BenchmarkPageId.RESULTS -> BenchmarkBack.CONFIGURATION
    else -> BenchmarkBack.PARENT
}

internal data class BenchmarkRequest(
    val configuration: BenchmarkConfiguration,
    val network: PhysicalNetwork,
    val plan: ResolvedPlan?,
    val fromHistory: Boolean = false,
)

internal data class CompletedBenchmark(
    val request: BenchmarkRequest,
    val result: BenchmarkResult?,
    val file: File?,
    val problem: Int? = null,
)

internal data class ServiceDetails(val comparison: BenchmarkComparison, val row: ResolverStatistics)

internal class BenchmarkScreenWake(alreadySet: Boolean, request: () -> Unit, private val release: () -> Unit) {
    private var owned = !alreadySet

    init {
        if (owned) request()
    }

    fun close() {
        if (owned) {
            owned = false
            release()
        }
    }
}

internal class BenchmarkSession(initial: BenchmarkConfiguration) {
    private var pages by mutableStateOf(listOf(BenchmarkPageId.CONFIGURATION))
    val page get() = pages.last()
    var configuration by mutableStateOf(initial)
    var networkHandle by mutableStateOf<Long?>(null)
    var historyReplay by mutableStateOf<BenchmarkRequest?>(null)
    var plan by mutableStateOf<ResolvedPlan?>(null)
    var pendingPlan by mutableStateOf<ResolvedPlan?>(null)
        private set
    var completed by mutableStateOf<CompletedBenchmark?>(null)
    var details by mutableStateOf<ServiceDetails?>(null)
    var previews by mutableStateOf(emptyList<PreviewChoice>())
        private set
    var rendition by mutableStateOf<AssetIdentity?>(null)
        private set

    fun open(page: BenchmarkPageId) {
        pages = pages + page
    }

    fun parent() {
        if (page == BenchmarkPageId.PLAN_SUMMARY) pendingPlan = null
        if (pages.size > 1) pages = pages.dropLast(1)
    }

    fun previewPlan(candidate: ResolvedPlan) {
        check(page == BenchmarkPageId.PLANS)
        pendingPlan = candidate
        open(BenchmarkPageId.PLAN_SUMMARY)
    }

    fun usePendingPlan() {
        if (page != BenchmarkPageId.PLAN_SUMMARY) return
        plan = pendingPlan ?: return
        configurationPage()
    }

    fun configurationPage() {
        pendingPlan = null
        pages = listOf(BenchmarkPageId.CONFIGURATION)
    }

    fun running() {
        details = null
        pages = listOf(BenchmarkPageId.CONFIGURATION, BenchmarkPageId.RUNNING)
    }

    fun showDetails(selection: ServiceDetails) {
        details = selection
        open(BenchmarkPageId.DETAILS)
    }

    fun finished(run: CompletedBenchmark) {
        completed = run
        run.result?.let { result ->
            previews = (result.previewChoices + previews).distinctBy { it.programme to it.id }
                .groupBy { it.programme }.values.flatMap { it.take(8) }
            result.rounds.asReversed().firstNotNullOfOrNull { it.asset }?.let { rendition = it }
        }
        pages = listOf(BenchmarkPageId.CONFIGURATION, BenchmarkPageId.RESULTS)
    }
}
