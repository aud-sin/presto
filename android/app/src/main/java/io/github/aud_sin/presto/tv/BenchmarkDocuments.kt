package io.github.aud_sin.presto.tv

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.MeasurementPlan
import io.github.aud_sin.presto.tv.measurement.PlanError
import io.github.aud_sin.presto.tv.measurement.UnsupportedReport
import io.github.aud_sin.presto.tv.ui.ExportDialogStage
import io.github.aud_sin.presto.tv.ui.ExportDialogs
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class BenchmarkDocuments(
    val exportReport: (File, () -> Unit) -> Unit,
    val exportPlan: (MeasurementPlan, () -> Unit) -> Unit,
    val importPlan: () -> Unit,
    val exporting: Boolean,
)

private sealed class ExportRequest(val folder: ExportFolder, val restoreFocus: () -> Unit) {
    class Report(val source: File, restoreFocus: () -> Unit) : ExportRequest(ExportFolder.REPORTS, restoreFocus)
    class Plan(val source: MeasurementPlan, val time: Instant, restoreFocus: () -> Unit) :
        ExportRequest(ExportFolder.PLANS, restoreFocus)
}

@Composable
internal fun rememberBenchmarkDocuments(
    catalogues: Catalogues?,
    onPlan: (MeasurementPlan) -> Unit,
    message: (String) -> Unit,
    technicalErrors: Boolean = false,
): BenchmarkDocuments {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var request by remember { mutableStateOf<ExportRequest?>(null) }
    var pendingPicker by remember { mutableStateOf<ExportDocument?>(null) }
    var restoreAfterWrite by remember { mutableStateOf<(() -> Unit)?>(null) }
    var working by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf(ExportDialogStage.REPORT_TYPE) }
    var reportKind by remember { mutableStateOf(ReportExport.REDACTED) }

    fun finish() {
        working = false
        val restore = restoreAfterWrite
        restoreAfterWrite = null
        if (restore != null) scope.launch {
            withFrameNanos { }
            restore()
        }
    }

    fun exportError(error: Throwable): String = resources.getString(when {
        error is UnsupportedReport -> R.string.export_unsupported_report
        storageFull(error) -> R.string.export_storage_full
        else -> R.string.bench_doc_export_failed
    })

    fun exportSuccess(document: ExportDocument, file: ExportedFile) = resources.getString(
        if (document.folder == ExportFolder.REPORTS) R.string.export_report_success else R.string.export_plan_success,
        file.name, file.location,
    )

    val export = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { response ->
        val document = pendingPicker
        pendingPicker = null
        val uri = pickerDestination(response.resultCode == Activity.RESULT_OK, response.data?.data)
            ?.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }
        if (uri == null) {
            message(resources.getString(R.string.export_no_location))
            finish()
        } else scope.launch {
            try {
                if (document == null) {
                    withContext(Dispatchers.IO) { discardPickedDocument(context.contentResolver, uri) }
                    throw IOException("The export request is no longer available.")
                }
                val file = withContext(Dispatchers.IO) { writePickedDocument(context, uri, document) }
                message(exportSuccess(document, file))
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message(exportError(error))
            } finally {
                finish()
            }
        }
    }

    fun save(target: ExportRequest, downloads: Boolean) {
        if (working) return
        request = null
        restoreAfterWrite = target.restoreFocus
        working = true
        val kind = reportKind
        scope.launch {
            try {
                val document = withContext(Dispatchers.IO) {
                    when (target) {
                        is ExportRequest.Report -> reportDocument(target.source, kind,
                            catalogues ?: throw IOException("The public resolver catalogue is unavailable."))
                        is ExportRequest.Plan -> planDocument(target.source, target.time)
                    }
                }
                if (downloads && Build.VERSION.SDK_INT >= 29) {
                    val file = withContext(Dispatchers.IO) { writeDownloadsDocument(context.contentResolver, document) }
                    message(exportSuccess(document, file))
                } else if (!downloads) {
                    val intent = documentIntent(Intent.ACTION_CREATE_DOCUMENT, "application/json")
                        .putExtra(Intent.EXTRA_TITLE, document.name)
                    pendingPicker = document
                    try {
                        export.launch(intent)
                    } catch (_: ActivityNotFoundException) {
                        pendingPicker = null
                        message(resources.getString(R.string.bench_doc_no_export))
                    } catch (_: SecurityException) {
                        pendingPicker = null
                        message(resources.getString(R.string.bench_doc_no_export))
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                pendingPicker = null
                message(exportError(error))
            } catch (_: StackOverflowError) {
                message(resources.getString(R.string.bench_doc_export_failed))
            } finally {
                if (pendingPicker == null) finish()
            }
        }
    }

    request?.let { target ->
        ExportDialogs(stage, reportKind, target.folder, downloadsAvailable(Build.VERSION.SDK_INT),
            selectKind = { kind ->
                reportKind = kind
                stage = if (kind == ReportExport.FULL) ExportDialogStage.FULL_WARNING else ExportDialogStage.LOCATION
            },
            confirmFull = { stage = ExportDialogStage.LOCATION },
            save = { downloads -> save(target, downloads) },
            back = {
                when {
                    stage == ExportDialogStage.FULL_WARNING -> stage = ExportDialogStage.REPORT_TYPE
                    stage == ExportDialogStage.LOCATION && target is ExportRequest.Report ->
                        stage = if (reportKind == ReportExport.FULL) ExportDialogStage.FULL_WARNING else ExportDialogStage.REPORT_TYPE
                    else -> {
                        request = null
                        message(resources.getString(R.string.export_cancelled))
                        restoreAfterWrite = target.restoreFocus
                        finish()
                    }
                }
            },
        )
    }

    fun load(open: () -> InputStream?) {
        scope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    open()?.use(MeasurementPlan::read) ?: throw IOException("Could not open the plan.")
                }
                onPlan(plan)
                message(resources.getString(R.string.bench_doc_plan_loaded))
            } catch (error: PlanError) {
                message(when {
                    technicalErrors -> error.message.orEmpty()
                    error.programmeUnavailable -> resources.getString(R.string.bench_plan_programme_unavailable)
                    else -> resources.getString(R.string.bench_doc_bad_plan)
                })
            } catch (_: IOException) {
                message(resources.getString(R.string.bench_doc_read_failed))
            } catch (_: SecurityException) {
                message(resources.getString(R.string.bench_doc_read_denied))
            }
        }
    }

    val import = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { response ->
        val uri = response.data?.data
        if (response.resultCode == Activity.RESULT_OK && uri != null) load { context.contentResolver.openInputStream(uri) }
    }
    return BenchmarkDocuments(exportReport = { file, restore ->
        if (!working && request == null) {
            stage = ExportDialogStage.REPORT_TYPE
            reportKind = ReportExport.REDACTED
            request = ExportRequest.Report(file, restore)
        }
    }, exportPlan = { plan, restore ->
        if (!working && request == null) {
            stage = ExportDialogStage.LOCATION
            request = ExportRequest.Plan(plan, Instant.now(), restore)
        }
    }, importPlan = {
        try {
            import.launch(documentIntent(Intent.ACTION_OPEN_DOCUMENT, "*/*"))
        } catch (_: ActivityNotFoundException) {
            val debugPlan = File(context.filesDir, "presto-plan.json")
            if (BuildConfig.DEBUG && debugPlan.isFile) load(debugPlan::inputStream)
            else message(resources.getString(R.string.bench_doc_no_picker))
        }
    }, exporting = working)
}

private fun documentIntent(action: String, mimeType: String) = Intent(action)
    .addCategory(Intent.CATEGORY_OPENABLE).setType(mimeType).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
