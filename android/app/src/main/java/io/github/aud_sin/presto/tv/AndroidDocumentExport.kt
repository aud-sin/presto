package io.github.aud_sin.presto.tv

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun storageFull(error: Throwable): Boolean =
    generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }.any {
        it is SQLiteFullException || it is ErrnoException && it.errno == OsConstants.ENOSPC ||
            it is IOException && it.message?.contains("ENOSPC (No space left on device)") == true
    }

internal suspend fun writePickedDocument(context: Context, uri: Uri, document: ExportDocument): ExportedFile {
    val resolver = context.contentResolver
    val scope = currentCoroutineContext()
    return writePendingDocument(
        create = { uri },
        write = { resolver.writeJson(it, document.contents, scope) },
        publish = {
            val name = resolver.query(it, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf(String::isNotBlank) else null
            } ?: throw IOException("The provider did not return the document name.")
            ExportedFile(name, pickedLocation(context, it))
        },
        discard = { discardPickedDocument(resolver, it) },
    )
}

internal fun discardPickedDocument(resolver: ContentResolver, uri: Uri) {
    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
}

private fun pickedLocation(context: Context, uri: Uri): String {
    val authority = requireNotNull(uri.authority)
    if (authority == "com.android.externalstorage.documents") {
        val id = DocumentsContract.getDocumentId(uri)
        return id.substringBeforeLast('/', missingDelimiterValue = "").ifBlank { id.substringBefore(':') }
    }
    if (authority == "com.android.providers.downloads.documents") {
        val id = DocumentsContract.getDocumentId(uri)
        if (id.startsWith("raw:")) return id.removePrefix("raw:").substringBeforeLast('/')
    }
    return context.packageManager.resolveContentProvider(authority, 0)
        ?.loadLabel(context.packageManager)?.toString()?.takeIf(String::isNotBlank) ?: authority
}

@RequiresApi(29)
internal suspend fun writeDownloadsDocument(resolver: ContentResolver, document: ExportDocument): ExportedFile {
    val scope = currentCoroutineContext()
    return writePendingDocument(
        create = {
            scope.ensureActive()
            // MediaProvider allocates a unique file during insert, including for files owned by other apps.
            resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, document.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(MediaStore.MediaColumns.RELATIVE_PATH, document.folder.path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })
        },
        write = { uri ->
            resolver.writeJson(uri, document.contents, scope)
        },
        publish = { uri ->
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) != 1) throw IOException("Could not publish the export file.")
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)?.takeIf(String::isNotBlank)
                    val path = cursor.getString(1)?.takeIf(String::isNotBlank)
                    if (name != null && path != null) ExportedFile(name, path) else null
                } else null
            } ?: throw IOException("The provider did not return the published file location.")
        },
        discard = { uri -> runCatching { resolver.delete(uri, null, null) } },
    )
}

private fun ContentResolver.writeJson(uri: Uri, contents: String, scope: CoroutineContext) {
    scope.ensureActive()
    val output = openOutputStream(uri, "wt") ?: throw IOException("Could not open the export destination.")
    output.bufferedWriter(Charsets.UTF_8).use { writer ->
        for (offset in contents.indices step 8192) {
            scope.ensureActive()
            writer.write(contents, offset, minOf(8192, contents.length - offset))
        }
    }
    scope.ensureActive()
}
