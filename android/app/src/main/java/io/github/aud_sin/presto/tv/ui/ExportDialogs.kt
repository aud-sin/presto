package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.aud_sin.presto.tv.ExportFolder
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.ReportExport

internal enum class ExportDialogStage { REPORT_TYPE, FULL_WARNING, LOCATION }

@Composable
internal fun ExportDialogs(
    stage: ExportDialogStage,
    reportKind: ReportExport,
    folder: ExportFolder,
    downloadsAvailable: Boolean,
    selectKind: (ReportExport) -> Unit,
    confirmFull: () -> Unit,
    save: (Boolean) -> Unit,
    back: () -> Unit,
) {
    when (stage) {
        ExportDialogStage.REPORT_TYPE -> ExportChoices(R.string.bench_export_report, back) { focus ->
            ExportChoice(R.string.export_redacted, R.string.export_redacted_description,
                modifier = if (reportKind == ReportExport.REDACTED) Modifier.focusRequester(focus) else Modifier) {
                selectKind(ReportExport.REDACTED)
            }
            ExportChoice(R.string.export_full, R.string.export_full_description,
                modifier = if (reportKind == ReportExport.FULL) Modifier.focusRequester(focus) else Modifier) {
                selectKind(ReportExport.FULL)
            }
        }
        ExportDialogStage.FULL_WARNING -> BenchmarkConfirm(
            R.string.export_full_warning_title, R.string.export_full_warning, R.string.export_continue,
            dismiss = back, onConfirm = confirmFull, preferHorizontalActions = true,
        )
        ExportDialogStage.LOCATION -> ExportChoices(R.string.export_location, back) { focus ->
            ExportChoice(R.string.export_choose_location, R.string.export_picker_description,
                modifier = Modifier.focusRequester(focus)) { save(false) }
            if (downloadsAvailable) ExportChoice(R.string.export_downloads, detail = folder.path) { save(true) }
        }
    }
}

@Composable
private fun ExportChoices(title: Int, back: () -> Unit, options: @Composable (FocusRequester) -> Unit) {
    val focus = remember { FocusRequester() }
    var waiting by remember { mutableStateOf(true) }
    Dialog(onDismissRequest = back) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().background(LocalPrestoColours.current.surface, TvTokens.dialogueShape)
                .verticalScroll(rememberScrollState()).padding(TvTokens.gutter).onGloballyPositioned {
                    if (waiting) {
                        waiting = false
                        focus.requestFocus()
                    }
                },
            verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
        ) {
            BenchmarkHeading(stringResource(title))
            options(focus)
            BenchmarkAction(stringResource(R.string.bench_back), back, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ExportChoice(
    label: Int,
    description: Int? = null,
    detail: String? = null,
    modifier: Modifier = Modifier,
    select: () -> Unit,
) {
    PrestoSettingsRow(stringResource(label), null, label, modifier, showChevron = false,
        description = description?.let { stringResource(it) } ?: detail, onClick = select)
}
