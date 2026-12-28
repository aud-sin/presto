package io.github.aud_sin.presto.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.playback.FormalPlayRejection
import io.github.aud_sin.presto.tv.playback.FormalPlayback
import io.github.aud_sin.presto.tv.playback.FormalPlaybackPage
import io.github.aud_sin.presto.tv.playback.PlaybackPlayer
import io.github.aud_sin.presto.tv.playback.PreparingPlaybackPlayer
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportOutcome

@Composable
internal fun FormalPlaybackScreen(owner: FormalPlayback, page: FormalPlaybackPage, setup: PlaybackSetupHost) {
    val preparingPlay by setup.preparingFormalPlay.collectAsState()
    val previous = when (page) {
        is FormalPlaybackPage.Failed -> page.current
        is FormalPlaybackPage.Report -> page.current
        else -> null
    }
    if (preparingPlay && previous != null) {
        val content = previous.initialRequest.content
        PreparingPlaybackPlayer(content.programme, content.trailer, setup::cancelFormalPreparation)
        return
    }
    when (page) {
        FormalPlaybackPage.Setup -> Unit
        is FormalPlaybackPage.Opening -> PreparingPlaybackPlayer(page.request.content.programme,
            page.request.content.trailer, owner::stopOpening)
        FormalPlaybackPage.Finalising -> {
            BackHandler {}
            PlaybackSessionMessage(R.string.playback_session_finalising)
        }
        is FormalPlaybackPage.Player -> PlaybackPlayer(page.native, page.interaction,
            page.request.content.programme, page.request.content.trailer, page.request.network.dns)
        is FormalPlaybackPage.Failed -> {
            val configuration by setup.context.configuration.collectAsState()
            val first = remember(page.current) { FocusRequester() }
            val canRetry = setup.canStartAgain(configuration, page.current)
            val back = { if (owner.returnToSetup(page.current)) setup.restoreAfterPlayback() }
            BackHandler(onBack = back)
            PlaybackSessionMessage(R.string.playback_session_failed) {
                if (canRetry) PrestoButton({ setup.startAgain(page.current) },
                    Modifier.focusRequester(first).focusOnFirstPlacement(first)) {
                    Text(stringResource(R.string.playback_session_try_again))
                }
                PrestoButton({ owner.viewFailureReport(page.current) },
                    if (canRetry) Modifier else Modifier.focusRequester(first).focusOnFirstPlacement(first)) {
                    Text(stringResource(R.string.playback_session_view_report))
                }
                PrestoButton(back) { Text(stringResource(R.string.playback_session_back_to_setup)) }
                setup.playRejection?.let { Text(stringResource(formalPlayRejectionLabel(it))) }
            }
        }
        is FormalPlaybackPage.Report -> {
            val configuration by setup.context.configuration.collectAsState()
            val again = if (page.current.report.outcome == PlaybackReportOutcome.FAILED) R.string.playback_session_try_again
                else R.string.playback_session_replay
            CurrentPlaybackReportHost(page.current,
                againLabel = again.takeIf { setup.canStartAgain(configuration, page.current) },
                again = { setup.startAgain(page.current) }, rejection = setup.playRejection) {
                if (owner.returnToSetup(page.current)) setup.restoreAfterPlayback()
            }
        }
    }
}

internal fun formalPlayRejectionLabel(reason: FormalPlayRejection): Int = when (reason) {
    FormalPlayRejection.STALE_CONFIRMATION -> R.string.playback_session_setup_changed
    FormalPlayRejection.PRE_PLAY_WORK_NOT_RELEASED -> R.string.playback_session_setup_busy
    FormalPlayRejection.MATERIAL_NOT_CURRENT, FormalPlayRejection.PREPARATION_NOT_SETTLED -> R.string.playback_play_needs_preparation
    else -> R.string.playback_session_admission_failed
}

@Composable
private fun PlaybackSessionMessage(title: Int, actions: @Composable () -> Unit = {}) {
    val mobile = LocalMobileCompatibility.current
    Column(Modifier.fillMaxSize().background(LocalPrestoColours.current.background).safeDrawingPadding()
        .then(if (mobile) Modifier.verticalScroll(rememberScrollState()) else Modifier)
        .padding(if (mobile) 16.dp else 48.dp),
        verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
        PageTitle(title)
        actions()
    }
}
