package io.github.aud_sin.presto.tv

import android.content.Context
import io.github.aud_sin.presto.tv.measurement.BundledPreviewCatalogue
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.PendingPreviewCatalogueWrite
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueRepository
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueSettlementFailure
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueStorage
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.PublicPreviewDiscovery
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.httpsExchange
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

internal object AndroidPreviewCatalogue {
    private var repository: PreviewCatalogueRepository? = null

    /** Open on a worker thread. Instantiation only reads assets and private metadata. */
    @Synchronized
    fun open(context: Context, exchange: (HttpTask, ProbeControl) -> HttpReply): PreviewCatalogueRepository =
        repository ?: create(context.applicationContext, exchange).also { repository = it }

    private fun create(context: Context, exchange: (HttpTask, ProbeControl) -> HttpReply): PreviewCatalogueRepository {
        fun readAsset(path: String) = context.assets.open(path).bufferedReader().use { it.readText() }
        return create(::readAsset,
            AtomicPreviewCatalogueStorage(File(context.noBackupFilesDir, "preview-catalogue.json")),
            CoroutineScope(SupervisorJob() + Dispatchers.IO), exchange)
    }

    internal fun create(
        readAsset: (String) -> String,
        storage: PreviewCatalogueStorage,
        scope: CoroutineScope,
        exchange: (HttpTask, ProbeControl) -> HttpReply = { task, control -> publicPreviewExchange(task, control) },
    ): PreviewCatalogueRepository {
        val programmes = ProgrammeCatalogue.load(readAsset)
        val bundled = BundledPreviewCatalogue.load(programmes, readAsset)
        return PreviewCatalogueRepository(programmes, bundled, storage, PublicPreviewDiscovery(exchange), scope)
    }
}

internal const val PUBLIC_PREVIEW_TIMEOUT_MS = 15_000

internal fun publicPreviewExchange(task: HttpTask, control: ProbeControl, timeoutMs: Int = PUBLIC_PREVIEW_TIMEOUT_MS) =
    httpsExchange(task, null, "app_default_unverified", task.cap, timeoutMs, control)

internal class AtomicPreviewCatalogueStorage(private val file: File) : PreviewCatalogueStorage {
    override fun read(): String? = try {
        file.readText()
    } catch (_: FileNotFoundException) {
        null
    }

    override fun stage(text: String): PendingPreviewCatalogueWrite {
        // The staging file shares the private directory and filesystem with the committed file.
        val staging = file.resolveSibling("${file.name}.new")
        try {
            FileOutputStream(staging).use {
                it.write((text + "\n").encodeToByteArray())
                it.fd.sync()
            }
        } catch (failure: IOException) {
            discardStaging(staging)
            throw failure
        }
        return object : PendingPreviewCatalogueWrite {
            override fun commit() {
                Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }

            override fun close() {
                discardStaging(staging)
            }
        }
    }

    private fun discardStaging(staging: File) {
        try {
            Files.deleteIfExists(staging.toPath())
        } catch (_: IOException) {
            throw PreviewCatalogueSettlementFailure()
        }
    }
}
