package io.github.aud_sin.presto.tv

import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.MeasurementPlan
import io.github.aud_sin.presto.tv.measurement.SavedBenchmark
import io.github.aud_sin.presto.tv.measurement.checkFullReportCredentials
import io.github.aud_sin.presto.tv.measurement.redactReport
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class ReportExport { REDACTED, FULL }
internal enum class ExportFolder(val path: String) {
    REPORTS("Download/Presto/Reports/"), PLANS("Download/Presto/Plans/"),
}

internal data class ExportDocument(val name: String, val folder: ExportFolder, val contents: String)
internal data class ExportedFile(val name: String, val location: String)

private val exportTimestamp = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss", Locale.UK)

internal fun reportDocument(
    file: File, kind: ReportExport, catalogues: Catalogues, zone: ZoneId = ZoneId.systemDefault(),
): ExportDocument {
    val source = file.readBenchmarkReport()
    val saved = SavedBenchmark.read(source)
    val time = saved.finished ?: saved.started ?: throw IOException("No measurement timestamp is available.")
    val (suffix, document) = when (kind) {
        ReportExport.REDACTED -> "redacted.json" to redactReport(source, catalogues)
        ReportExport.FULL -> {
            checkFullReportCredentials(source, catalogues)
            "presto.json" to source
        }
    }
    return ExportDocument("presto-${exportTimestamp.format(time.atZone(zone))}.$suffix", ExportFolder.REPORTS,
        document.toString(2) + "\n")
}

internal fun planDocument(
    plan: MeasurementPlan, time: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault(),
) = ExportDocument("presto-plan-${exportTimestamp.format(time.atZone(zone))}.json",
    ExportFolder.PLANS, plan.record().toString(2) + "\n")

internal fun downloadsAvailable(apiLevel: Int) = apiLevel >= 29

// Android may return RESULT_CANCELED both for a dismissed picker and for a placeholder activity.
internal fun <T> pickerDestination(accepted: Boolean, destination: T?): T? = destination.takeIf { accepted }

internal fun <T> writePendingDocument(
    create: () -> T?,
    write: (T) -> Unit,
    publish: (T) -> ExportedFile,
    discard: (T) -> Unit,
): ExportedFile {
    val target = create() ?: throw IOException("Could not create the export file.")
    var published = false
    try {
        write(target)
        return publish(target).also { published = true }
    } finally {
        if (!published) discard(target)
    }
}
