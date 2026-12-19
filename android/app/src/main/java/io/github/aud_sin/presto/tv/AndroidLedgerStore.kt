package io.github.aud_sin.presto.tv

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import io.github.aud_sin.presto.tv.measurement.BudgetLedger
import io.github.aud_sin.presto.tv.measurement.LedgerBalance
import io.github.aud_sin.presto.tv.measurement.LedgerDatabase
import io.github.aud_sin.presto.tv.measurement.LedgerError
import io.github.aud_sin.presto.tv.measurement.withLedgerLock
import java.io.File
import java.nio.file.Files

internal class AndroidLedgerStore(filesDir: File) {
    private val directory = File(filesDir, "benchmark-ledgers")

    fun list(): List<File> = directory.listFiles { file -> file.isFile && file.extension == "sqlite" }
        .orEmpty().sortedBy { it.name }

    fun create(maxBytes: Long, maxRequests: Int): File {
        if (!directory.isDirectory && !directory.mkdirs()) throw LedgerError("Could not create the shared budget directory.")
        val file = File.createTempFile("ledger-${System.currentTimeMillis()}-", ".new", directory)
        val ready = File(directory, file.nameWithoutExtension + ".sqlite")
        try {
            open(file) { it.initialise(maxBytes, maxRequests) }
            Files.move(file.toPath(), ready.toPath())
        } finally {
            SQLiteDatabase.deleteDatabase(file)
        }
        return ready
    }

    fun balance(file: File): LedgerBalance = open(file) { it.totals() }

    fun <T> run(file: File, action: (BudgetLedger) -> T): T = withLedgerLock(file) {
        open(file, action)
    }

    private fun <T> open(file: File, action: (BudgetLedger) -> T): T {
        return try {
            // Preserve a damaged ledger for diagnosis if SQLite reports corruption.
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE) { }.use { database ->
                action(BudgetLedger(AndroidLedgerDatabase(database)))
            }
        } catch (_: SQLiteException) {
            throw LedgerError("The shared budget ledger could not be opened or updated.")
        }
    }
}

private class AndroidLedgerDatabase(private val database: SQLiteDatabase) : LedgerDatabase {
    override fun execute(sql: String, vararg arguments: Any) {
        database.execSQL(sql, arguments)
    }

    override fun row(sql: String): LongArray = database.rawQuery(sql, null).use { cursor ->
        if (!cursor.moveToFirst()) return@use longArrayOf()
        val values = LongArray(cursor.columnCount, cursor::getLong)
        if (cursor.moveToNext()) throw LedgerError("The shared budget ledger has an invalid balance.")
        values
    }

    override fun <T> transaction(action: () -> T): T {
        database.beginTransaction()
        try {
            val result = action()
            database.setTransactionSuccessful()
            return result
        } finally {
            database.endTransaction()
        }
    }
}
