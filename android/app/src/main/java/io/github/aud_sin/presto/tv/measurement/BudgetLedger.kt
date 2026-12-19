package io.github.aud_sin.presto.tv.measurement

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException

internal class LedgerError(message: String) : IOException(message)

internal data class LedgerBalance(
    val maxBytes: Long,
    val maxRequests: Int,
    val requestsUsed: Int,
    val confirmedBytes: Long,
    val uncertainBytes: Long,
) {
    val remainingBytes get() = maxBytes - confirmedBytes - uncertainBytes
    val remainingRequests get() = maxRequests - requestsUsed

    fun record() = json(
        "schema_version" to 1, "max_bytes" to maxBytes, "max_requests" to maxRequests,
        "requests_used" to requestsUsed, "confirmed_bytes" to confirmedBytes, "uncertain_reserved_bytes" to uncertainBytes,
        "remaining_bytes" to remainingBytes, "remaining_requests" to remainingRequests,
    )
}

// The ledger uses the Android system SQLite driver. Offline tests run the same SQLite statements on the JVM.
internal interface LedgerDatabase {
    fun execute(sql: String, vararg arguments: Any)
    fun row(sql: String): LongArray
    fun <T> transaction(action: () -> T): T
}

internal class BudgetLedger(private val db: LedgerDatabase) {
    fun initialise(maxBytes: Long, maxRequests: Int) {
        require(maxBytes > 0 && maxRequests > 0)
        db.transaction {
            db.execute("CREATE TABLE limits (version INTEGER CHECK (version = 1), bytes INTEGER NOT NULL CHECK (bytes > 0), " +
                "requests INTEGER NOT NULL CHECK (requests > 0))")
            db.execute("INSERT INTO limits VALUES (1, ?, ?)", maxBytes, maxRequests)
            db.execute("""CREATE TABLE attempts (
                id INTEGER PRIMARY KEY, kind TEXT NOT NULL, reserved INTEGER NOT NULL CHECK (reserved >= 0),
                actual INTEGER CHECK (actual IS NULL OR (actual >= 0 AND actual <= reserved)))
            """.trimIndent())
        }
    }

    fun totals(): LedgerBalance {
        val row = db.row("""SELECT limits.version, limits.bytes, limits.requests, counts.requests, counts.confirmed, counts.held
            FROM limits CROSS JOIN (
                SELECT COUNT(*) AS requests, COALESCE(SUM(actual), 0) AS confirmed,
                    COALESCE(SUM(CASE WHEN actual IS NULL THEN reserved ELSE 0 END), 0) AS held
                FROM attempts
            ) AS counts
        """.trimIndent())
        if (row.size != 6 || row[0] != 1L || row[1] <= 0L || row[2] !in 1..Int.MAX_VALUE.toLong() ||
            row[3] !in 0..row[2] || row[4] !in 0..row[1] || row[5] !in 0..row[1] - row[4]) {
            throw LedgerError("The budget ledger has an unsupported or damaged format.")
        }
        return LedgerBalance(row[1], row[2].toInt(), row[3].toInt(), row[4], row[5])
    }

    fun reserve(kind: String, bytes: Long): Long? {
        require(bytes >= 0)
        return db.transaction {
            val allowance = totals()
            if (allowance.remainingRequests == 0 || bytes > allowance.remainingBytes) null
            else {
                db.execute("INSERT INTO attempts (kind, reserved, actual) VALUES (?, ?, CASE WHEN ? = 0 THEN 0 END)",
                    kind, bytes, bytes)
                db.row("SELECT last_insert_rowid()").single()
            }
        }
    }

    fun settle(id: Long, actual: Long) = db.transaction {
        db.execute("UPDATE attempts SET actual = ? WHERE id = ? AND actual IS NULL AND ? BETWEEN 0 AND reserved",
            actual, id, actual)
        if (db.row("SELECT changes()").single() != 1L) {
            throw LedgerError("The attempt is missing, already settled or outside its reservation.")
        }
    }

    fun releaseUnsubmittedDns(id: Long, kind: String) = db.transaction {
        db.execute("DELETE FROM attempts WHERE id = ? AND kind = ? AND reserved = 0 AND actual = 0", id, kind)
        if (db.row("SELECT changes()").single() != 1L) throw LedgerError("The unsubmitted DNS reservation is missing.")
    }
}

internal fun <T> withLedgerLock(file: File, action: () -> T): T =
    RandomAccessFile(File(file.parentFile, file.name + ".lock"), "rw").use { lockFile ->
        val lease = try { lockFile.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            ?: throw LedgerError("The shared budget ledger is already in use.")
        lease.use { action() }
    }

// Run-local accounting stays separate from the persistent totals, including uncertain older attempts.
internal class RunBudget(private val maxBytes: Long?, private val maxRequests: Int?, private val ledger: BudgetLedger?) {
    init {
        require((maxBytes == null) == (maxRequests == null))
        require(maxBytes != null || ledger == null)
    }

    private val initial = ledger?.totals()
    private var bytes = 0L
    private val attempts = linkedMapOf<String, Int>()
    private val requestsUsed get() = attempts.values.sum()
    val remainingBytes get() = maxBytes?.let { minOf(it, initial?.remainingBytes ?: it) - bytes }
    val remainingRequests get() = maxRequests?.let { minOf(it, initial?.remainingRequests ?: it) - requestsUsed }
    val exhausted get() = remainingBytes == 0L || remainingRequests == 0

    private fun charge(kind: String, reservation: Long): Long? {
        if (remainingRequests?.let { it <= 0 } == true) return null
        val id = if (ledger == null) 0L else ledger.reserve(kind, reservation) ?: return null
        attempts[kind] = attempts.getOrDefault(kind, 0) + 1
        return id
    }

    fun beginDns(kind: String): Boolean = charge(kind, 0) != null

    fun platformDns(kind: String, resolve: (() -> Boolean) -> PlatformDnsResult): PlatformDnsResult {
        var reservation: Long? = null
        val result = resolve {
            check(reservation == null)
            charge(kind, 0).also { reservation = it } != null
        }
        val id = reservation
        if (id != null && result.startedUtc == null) {
            ledger?.releaseUnsubmittedDns(id, kind)
            val count = attempts.getValue(kind)
            if (count == 1) attempts.remove(kind) else attempts[kind] = count - 1
        }
        return result
    }

    fun <T> http(kind: String, cap: Long, action: (Long, (Int) -> Unit) -> T): T? {
        val limit = minOf(remainingBytes ?: cap, cap)
        if (limit <= 0) return null
        val id = charge(kind, limit) ?: return null
        val before = bytes
        try {
            return action(limit) { size ->
                require(size >= 0 && size <= limit - (bytes - before))
                bytes += size
            }
        } finally {
            ledger?.settle(id, bytes - before)
        }
    }

    fun usage() = BudgetUsage(maxBytes, maxRequests, bytes, attempts.toMap())
    fun finalUsage() = usage().copy(shared = ledger?.totals())
}
