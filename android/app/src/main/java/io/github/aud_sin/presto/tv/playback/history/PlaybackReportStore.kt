package io.github.aud_sin.presto.tv.playback.history

import io.github.aud_sin.presto.tv.ReportProblem
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException

internal data class PlaybackHistoryRecord(
    val id: String,
    val report: PlaybackReport?,
    val problem: ReportProblem? = null,
)

internal enum class PlaybackReportSave { SAVED, ALREADY_SAVED, FENCED, FAILED }

/** One process owner. Call disk operations on an I/O dispatcher. */
internal class PlaybackReportStore(
    noBackupFilesDir: File,
    private val atomicMove: (Path, Path) -> Unit = { from, to -> Files.move(from, to, ATOMIC_MOVE) },
    private val readText: (Path) -> String = { path ->
        Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true)
    },
    private val deleteFile: (Path) -> Unit = { Files.deleteIfExists(it) },
) {
    private val directory = noBackupFilesDir.toPath().resolve("playback-reports")
    private val disk = Any()
    private val clearBoundary = AtomicLong()
    private val removed = MutableStateFlow(emptySet<String>())
    val removedRecords = removed.asStateFlow()

    /**
     * The formal owner must call this once as part of receiving a seal, before dispatching disk work.
     * Both the first save and any permitted retry use this same detached submission.
     */
    fun prepare(report: PlaybackReport, beforeCommit: (() -> Unit)? = null): Submission {
        val boundary = clearBoundary.get()
        return PendingReport("${report.id}.json", boundary, PlaybackReportJson.encode(report), beforeCommit)
    }

    internal interface Submission {
        fun save(): PlaybackReportSave
    }

    private inner class PendingReport(
        private val name: String,
        private val boundary: Long,
        private val json: String,
        private val beforeCommit: (() -> Unit)?,
    ) : Submission {
        override fun save(): PlaybackReportSave = synchronized(disk) {
            if (boundary != clearBoundary.get() || name in removed.value) return@synchronized PlaybackReportSave.FENCED
            try {
                val path = directory.resolve(name)
                val existing = attributes(path)
                when {
                    existing == null -> {
                        commit(path, json, beforeCommit)
                        PlaybackReportSave.SAVED
                    }
                    existing.isRegularFile && readText(path) == json -> PlaybackReportSave.ALREADY_SAVED
                    else -> PlaybackReportSave.FAILED
                }
            } catch (_: IOException) {
                PlaybackReportSave.FAILED
            } catch (_: SecurityException) {
                PlaybackReportSave.FAILED
            }
        }
    }

    fun history(): List<PlaybackHistoryRecord> = synchronized(disk) {
        reportFiles().map(::read).sortedWith(
            compareByDescending<PlaybackHistoryRecord> { it.report?.terminalUtcMs }.thenBy { it.id },
        )
    }

    /** Reads a committed record by its History identity. Call on an I/O dispatcher. */
    fun readCommitted(id: String): PlaybackReport? = synchronized(disk) {
        val identity = id.removeSuffix(".json")
        val canonical = runCatching { "${UUID.fromString(identity)}.json" }.getOrNull()
        if (id != canonical || id in removed.value) return@synchronized null
        try {
            if (attributes(directory)?.isDirectory != true) return@synchronized null
            read(directory.resolve(id)).report
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun delete(record: PlaybackHistoryRecord): Boolean = synchronized(disk) {
        val name = record.id
        require(isReportName(name) && name == directory.resolve(name).fileName.toString())
        remove(directory.resolve(name)).also { if (it) removed.value += name }
    }

    fun clear(): Boolean = synchronized(disk) {
        val paths = storageFiles(includeStaging = true)
        clearBoundary.incrementAndGet()
        val cleared = mutableSetOf<String>()
        var success = true
        for (path in paths) {
            if (!remove(path)) success = false
            else if (isReportName(path.fileName.toString())) cleared.add(path.fileName.toString())
        }
        removed.value += cleared
        success
    }

    private fun reportFiles(): List<Path> = storageFiles(includeStaging = false)

    private fun storageFiles(includeStaging: Boolean): List<Path> {
        val state = attributes(directory) ?: return emptyList()
        if (!state.isDirectory) throw IOException("Playback History storage is unavailable.")
        return try {
            Files.newDirectoryStream(directory) {
                val name = it.fileName.toString()
                isReportName(name) || includeStaging && name.startsWith(".report-") && name.endsWith(".new")
            }.use { it.toList() }
        } catch (error: DirectoryIteratorException) {
            throw IOException("Could not list Playback History.", error)
        }
    }

    private fun read(path: Path): PlaybackHistoryRecord {
        val name = path.fileName.toString()
        fun invalid(problem: ReportProblem) = PlaybackHistoryRecord(name, null, problem)
        return try {
            if (attributes(path)?.isRegularFile != true) return invalid(ReportProblem.UNREADABLE)
            val report = PlaybackReportJson.decode(readText(path))
            if (name == "${report.id}.json") PlaybackHistoryRecord(name, report) else invalid(ReportProblem.CORRUPT)
        } catch (_: UnsupportedPlaybackReport) {
            invalid(ReportProblem.UNSUPPORTED)
        } catch (_: IOException) {
            invalid(ReportProblem.UNREADABLE)
        } catch (_: SecurityException) {
            invalid(ReportProblem.UNREADABLE)
        } catch (_: JSONException) {
            invalid(ReportProblem.CORRUPT)
        } catch (_: IllegalArgumentException) {
            invalid(ReportProblem.CORRUPT)
        }
    }

    private fun remove(path: Path): Boolean = try {
        deleteFile(path)
        attributes(path) == null
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun commit(path: Path, json: String, beforeCommit: (() -> Unit)?) {
        if (attributes(directory) == null) Files.createDirectories(directory)
        if (attributes(directory)?.isDirectory != true) throw IOException("Playback History storage is unavailable.")
        val staging = Files.createTempFile(directory, ".report-", ".new")
        try {
            FileOutputStream(staging.toFile()).use {
                it.write(json.encodeToByteArray())
                it.fd.sync()
            }
            beforeCommit?.invoke()
            atomicMove(staging, path)
        } finally {
            // An uncommitted staging file never appears in History.
            runCatching { Files.deleteIfExists(staging) }
        }
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun isReportName(name: String) = name.endsWith(".json") && '/' !in name && '\\' !in name && ':' !in name
}
