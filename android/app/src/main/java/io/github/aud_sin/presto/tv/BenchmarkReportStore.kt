package io.github.aud_sin.presto.tv

import android.util.AtomicFile
import io.github.aud_sin.presto.tv.measurement.BenchmarkResult
import io.github.aud_sin.presto.tv.measurement.SavedBenchmark
import io.github.aud_sin.presto.tv.measurement.UnsupportedReport
import io.github.aud_sin.presto.tv.measurement.report
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

private const val REPORT_SUFFIX = ".presto.json"
private const val LOCAL_REPORT_SUFFIX = ".local.presto.json"

internal data class StoredBenchmarkReport(val name: String, val contents: String)

internal fun storedBenchmarkReport(name: String, report: JSONObject, ordinaryConfiguration: JSONObject?): StoredBenchmarkReport =
    if (ordinaryConfiguration == null) StoredBenchmarkReport(name + REPORT_SUFFIX, report.toString(2))
    else StoredBenchmarkReport(name + LOCAL_REPORT_SUFFIX, JSONObject()
        .put("local_version", 1).put("ordinary_configuration", ordinaryConfiguration).put("report", report).toString(2))

private fun File.readLocalReport(): JSONObject {
    val parser = JSONTokener(readText())
    val document = parser.nextValue() as? JSONObject ?: throw JSONException("Invalid private benchmark report.")
    if (parser.nextClean() != '\u0000') throw JSONException("Invalid private benchmark report.")
    if (document.opt("local_version") != 1) throw UnsupportedReport()
    return document
}

internal fun File.readBenchmarkReport(): JSONObject =
    if (name.endsWith(LOCAL_REPORT_SUFFIX)) readLocalReport().getJSONObject("report")
    else JSONTokener(readText()).let { parser ->
        val report = parser.nextValue() as? JSONObject ?: throw JSONException("Invalid benchmark report.")
        if (parser.nextClean() != '\u0000') throw JSONException("Invalid benchmark report.")
        report
    }

internal enum class ReportProblem { CORRUPT, UNSUPPORTED, UNREADABLE }

internal data class HistoryRecord(
    val file: File,
    val result: SavedBenchmark?,
    val problem: ReportProblem? = null,
    val ordinaryConfiguration: JSONObject? = null,
) {
    val id get() = file.name
}

internal class BenchmarkReportStore(filesDir: File) {
    private val directory = File(filesDir, "benchmark-reports")

    fun latest(): File? = directory.listFiles { file -> file.name.endsWith(REPORT_SUFFIX) }
        ?.maxByOrNull { it.name }

    private fun reportFiles(): List<File> = directory.listFiles { file ->
        file.isFile && file.name.endsWith(REPORT_SUFFIX)
    }?.toList() ?: if (directory.exists()) throw IOException("Could not list private benchmark reports.") else emptyList()

    fun history(): List<HistoryRecord> = reportFiles().map { file ->
        try {
            if (file.name.endsWith(LOCAL_REPORT_SUFFIX)) {
                val local = file.readLocalReport()
                HistoryRecord(file, SavedBenchmark.read(local.getJSONObject("report")),
                    ordinaryConfiguration = local.optJSONObject("ordinary_configuration"))
            } else HistoryRecord(file, SavedBenchmark.read(file.readText()))
        } catch (_: UnsupportedReport) {
            HistoryRecord(file, null, ReportProblem.UNSUPPORTED)
        } catch (_: JSONException) {
            HistoryRecord(file, null, ReportProblem.CORRUPT)
        } catch (_: StackOverflowError) {
            HistoryRecord(file, null, ReportProblem.CORRUPT)
        } catch (_: IOException) {
            HistoryRecord(file, null, ReportProblem.UNREADABLE)
        }
    }.sortedWith(compareByDescending<HistoryRecord> { it.result?.finished ?: it.result?.started }.thenByDescending { it.id })

    fun delete(records: List<HistoryRecord>): Boolean = synchronized(reportFilesLock) {
        records.map { record ->
            val file = record.file
            file.parentFile == directory && file.name.endsWith(REPORT_SUFFIX) &&
                listOf(".new", ".bak", "").map { remove(File(directory, file.name + it)) }.all { it }
        }.all { it }
    }

    fun hasHistoryData(): Boolean = directory.list()?.isNotEmpty() ?: directory.exists()

    fun clearHistory(): Boolean = synchronized(reportFilesLock) {
        directory.listFiles()?.map(::removeHistoryEntry)?.all { it } ?: !directory.exists()
    }

    fun save(
        result: BenchmarkResult, ordinaryConfiguration: JSONObject? = null, configuredDns: List<String>? = null,
    ): File = synchronized(reportFilesLock) {
        val name = "benchmark-${result.finishedUtc.toEpochMilli()}-${UUID.randomUUID()}"
        val record = storedBenchmarkReport(name, result.report(BuildConfig.VERSION_NAME, configuredDns), ordinaryConfiguration)
        saveJson(directory, record.name, record.contents)
    }

    private fun saveJson(folder: File, name: String, contents: String): File {
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not create the private JSON directory.")
        val file = File(folder, name)
        val output = AtomicFile(file)
        val stream = output.startWrite()
        try {
            stream.write((contents + "\n").encodeToByteArray())
            output.finishWrite(stream)
        } catch (error: IOException) {
            output.failWrite(stream)
            throw error
        }
        if (!file.isFile) throw IOException("Could not commit the benchmark JSON.")
        return file
    }
}

private val reportFilesLock = Any()

private fun remove(file: File): Boolean = try {
    Files.deleteIfExists(file.toPath())
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}

private fun removeHistoryEntry(file: File): Boolean {
    val childrenRemoved = !Files.isDirectory(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
        (file.listFiles()?.map(::removeHistoryEntry)?.all { it } == true)
    return childrenRemoved && remove(file)
}
