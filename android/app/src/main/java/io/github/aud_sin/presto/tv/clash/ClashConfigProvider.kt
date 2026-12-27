package io.github.aud_sin.presto.tv.clash

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

private const val packageName = "com.github.metacubex.clash.meta"
private const val readGrant = Intent.FLAG_GRANT_READ_URI_PERMISSION
private const val expiryMillis = 24 * 60 * 60 * 1000L
private val tokenPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.yaml")

internal enum class ClashHandoff { OPENED, NOT_INSTALLED, ACCESS_FAILED, INVALID }

internal fun exportToClash(context: Context, config: ClashConfig): ClashHandoff {
    val directory = File(context.cacheDir, "clash-configs")
    val authority = "${context.packageName}.clash-config"
    fun uri(filename: String) = Uri.Builder().scheme("content").authority(authority).appendPath(filename).build()
    val file = File(directory, "${UUID.randomUUID()}.yaml")
    val source = uri(file.name)
    val install = Uri.Builder().scheme("clashmeta").authority("install-config")
        .appendQueryParameter("url", source.toString()).appendQueryParameter("name", config.name)
        .appendQueryParameter("type", "url").appendQueryParameter("update-interval", "0").build()
    val intent = Intent(Intent.ACTION_VIEW, install).setPackage(packageName).apply {
        clipData = ClipData.newRawUri("YAML", source)
        addFlags(readGrant)
    }
    if (intent.resolveActivity(context.packageManager) == null) return ClashHandoff.NOT_INSTALLED

    fun retire() {
        runCatching { context.revokeUriPermission(source, readGrant) }
        file.delete()
    }
    return try {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create configuration directory.")
        directory.listFiles().orEmpty().filter { tokenPattern.matches(it.name) && expired(it) }.forEach {
            context.revokeUriPermission(uri(it.name), readGrant)
            it.delete()
        }
        file.writeText(config.yaml(), Charsets.UTF_8)
        context.grantUriPermission(packageName, source, readGrant)
        context.startActivity(intent)
        ClashHandoff.OPENED
    } catch (_: ActivityNotFoundException) {
        retire()
        ClashHandoff.NOT_INSTALLED
    } catch (_: SecurityException) {
        retire()
        ClashHandoff.ACCESS_FAILED
    } catch (_: IOException) {
        retire()
        ClashHandoff.ACCESS_FAILED
    } catch (_: IllegalArgumentException) {
        retire()
        ClashHandoff.INVALID
    }
}

private fun expired(file: File): Boolean = System.currentTimeMillis() - file.lastModified() !in 0..expiryMillis

/** Only exact, temporarily granted configuration URIs can be read. */
class ClashConfigProvider : ContentProvider() {
    override fun onCreate() = true

    private fun configFile(uri: Uri): File {
        val owner = requireNotNull(context)
        val token = uri.pathSegments.singleOrNull()
        if (uri.scheme != "content" || uri.authority != "${owner.packageName}.clash-config" ||
            token == null || !tokenPattern.matches(token) || uri.query != null || uri.fragment != null) {
            throw FileNotFoundException("Invalid configuration URI.")
        }
        return File(File(owner.cacheDir, "clash-configs"), token).takeIf { it.isFile && !expired(it) }
            ?: throw FileNotFoundException("Configuration unavailable or expired.")
    }

    override fun getType(uri: Uri): String = "application/yaml"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Configuration is read-only.")
        return ParcelFileDescriptor.open(configFile(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?): Cursor {
        val file = configFile(uri)
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
            ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns.toTypedArray()).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) "DNS.yaml" else file.length() })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw SecurityException("Configuration is read-only.")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw SecurityException("Configuration is read-only.")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw SecurityException("Configuration is read-only.")
}
