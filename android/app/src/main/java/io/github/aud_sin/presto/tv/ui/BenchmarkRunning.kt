package io.github.aud_sin.presto.tv.ui

import android.os.SystemClock
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.BenchmarkProgress
import io.github.aud_sin.presto.tv.measurement.BenchmarkStage
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DEFAULT_GROUP
import io.github.aud_sin.presto.tv.measurement.MediaWork
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay

@Composable
internal fun BenchmarkRunning(
    startedMs: Long,
    updates: ReceiveChannel<BenchmarkProgress>,
    request: BenchmarkRequest,
    catalogues: Catalogues?,
    measuring: Boolean,
    cancelling: Boolean,
    focus: FocusRequester,
    cancel: () -> Unit,
) {
    var progress by remember(updates) { mutableStateOf<BenchmarkProgress?>(null) }
    var elapsedSeconds by remember(startedMs) { mutableStateOf(0L) }
    LaunchedEffect(updates) {
        for (update in updates) progress = update
    }
    LaunchedEffect(startedMs) {
        while (true) {
            elapsedSeconds = (SystemClock.elapsedRealtime() - startedMs) / 1_000
            delay(250)
        }
    }

    val current = progress
    val work = current?.determinateWork()
    val numbers = benchmarkNumbers()

    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        val mobile = LocalMobileCompatibility.current
        val diameter = minOf(190.dp, maxHeight * 0.4f, maxWidth * 0.48f)
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            ) {
                PageTitle(R.string.nav_benchmark)
                Box(Modifier.padding(vertical = 8.dp).size(diameter), contentAlignment = Alignment.Center) {
                    BenchmarkProgressRing(work)
                }
                Text(
                    stringResource(when (current?.stage) {
                        null, BenchmarkStage.DISCOVERY -> R.string.bench_stage_discovery
                        BenchmarkStage.DNS -> R.string.bench_stage_dns
                        BenchmarkStage.SCHEDULING -> R.string.bench_stage_scheduling
                        BenchmarkStage.MEDIA -> R.string.bench_stage_media
                        BenchmarkStage.RESULTS -> R.string.bench_stage_results
                    }),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
                if (work != null) {
                    RunCaption(stringResource(R.string.bench_work_scope, work.round, comparisonLabel(work.group, work.family)))
                    if (work.job?.let { it.profiles.size > 1 } == true) {
                        RunCaption(stringResource(R.string.bench_shared_download_caption))
                    }
                }
                current?.programme?.let { RunCaption(programmeTitle(it)) }
                current?.resolver?.let { id ->
                    val profile = if (id == CurrentNetworkDns.id) CurrentNetworkDns else catalogues?.profiles?.firstOrNull { it.id == id }
                    RunCaption(runningProfileLabel(profile, id))
                }
                if (request.plan != null) RunCaption(stringResource(R.string.bench_controlled))
                if (mobile) MobileFacts {
                    HistoryFact(R.string.bench_elapsed, stringResource(R.string.bench_elapsed_value, numbers.number(elapsedSeconds)))
                    HistoryFact(R.string.bench_downloaded, numbers.bytes(current?.budget?.bytesReceived ?: 0))
                }
            }
            if (mobile) {
                BenchmarkAction(
                    stringResource(when {
                        !measuring -> R.string.bench_stage_results
                        cancelling -> R.string.bench_cancelling
                        else -> R.string.bench_cancel
                    }),
                    cancel, Modifier.fillMaxWidth().focusRequester(focus), enabled = measuring && !cancelling,
                    destructive = true,
                )
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        RunCaption(stringResource(R.string.bench_elapsed))
                        Text(stringResource(R.string.bench_elapsed_value, numbers.number(elapsedSeconds)),
                            style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                    }
                    BenchmarkAction(
                        stringResource(when {
                            !measuring -> R.string.bench_stage_results
                            cancelling -> R.string.bench_cancelling
                            else -> R.string.bench_cancel
                        }),
                        cancel, Modifier.weight(0.8f).focusRequester(focus), enabled = measuring && !cancelling, minHeight = 54.dp,
                        destructive = true,
                    )
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        RunCaption(stringResource(R.string.bench_downloaded))
                        Text(numbers.bytes(current?.budget?.bytesReceived ?: 0),
                            style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun RunCaption(label: String) {
    Text(label, color = LocalPrestoColours.current.secondaryText, style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center)
}

@Composable
private fun BenchmarkProgressRing(work: MediaWork?) {
    val colours = LocalPrestoColours.current
    val fraction = work?.let { it.completed.toFloat() / it.total }
    val start = if (work == null) {
        val rotation by rememberInfiniteTransition(label = "activity").animateFloat(
            0f, 360f, infiniteRepeatable(tween(1800, easing = LinearEasing)), label = "activity angle",
        )
        rotation
    } else 0f
    val semantics = if (work == null) Modifier.progressSemantics()
        else Modifier.progressSemantics(work.completed.toFloat(), 0f..work.total.toFloat())
    Canvas(Modifier.fillMaxSize().then(semantics)) {
        val width = 8.dp.toPx()
        val inset = width / 2
        val bounds = Size(size.width - width, size.height - width)
        drawCircle(colours.secondaryText.copy(alpha = 0.3f), size.minDimension / 2 - inset, style = Stroke(width))
        val sweep = fraction?.times(360f) ?: 76f
        if (sweep > 0f) drawArc(colours.accent, -90f + start, sweep, false,
            topLeft = Offset(inset, inset), size = bounds, style = Stroke(width, cap = StrokeCap.Round))
    }
    val numbers = benchmarkNumbers()
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(work?.let { stringResource(R.string.bench_count_pair, numbers.number(it.completed), numbers.number(it.total)) } ?: "…",
            style = MaterialTheme.typography.headlineMedium)
        RunCaption(stringResource(if (work == null) R.string.bench_working else R.string.bench_work_processed))
    }
}

@Composable
internal fun comparisonLabel(group: String, family: Int): String =
    if (group == DEFAULT_GROUP) stringResource(R.string.bench_ipv, family)
    else stringResource(R.string.bench_comparison, group, family)
