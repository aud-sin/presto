package io.github.aud_sin.presto.tv.measurement

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BudgetLedgerTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun countsAcrossRunsAndKeepsAnUnsettledAttemptOnReopen() {
        val file = directory.newFile("shared.sqlite")
        TestLedgerDatabase(file).use { db ->
            val ledger = BudgetLedger(db)
            ledger.initialise(100, 5)
            val run = RunBudget(200, 10, ledger)
            assertTrue(run.beginDns("dns_udp"))
            assertEquals(12, run.http("segment", 40) { limit, receive ->
                assertEquals(40L, limit)
                assertEquals(40L, ledger.totals().uncertainBytes)
                receive(12)
                12
            })
            assertEquals(12L, run.finalUsage().bytesReceived)
            assertNotNull(ledger.reserve("segment", 33))
            // Closing without settlement simulates a process ending after its reservation committed.
        }
        TestLedgerDatabase(file).use { db ->
            val ledger = BudgetLedger(db)
            val run = RunBudget(90, 9, ledger)
            assertEquals(LedgerBalance(100, 5, 3, 12, 33), ledger.totals())
            assertEquals(55L, run.remainingBytes)
            assertEquals(2, run.remainingRequests)
            assertThrows(IOException::class.java) {
                run.http("segment", 90) { limit, receive ->
                    assertEquals(55L, limit)
                    receive(5)
                    throw IOException("Fixture interrupted after a partial read.")
                }
            }
            assertTrue(run.beginDns("dns_tcp"))
            assertFalse(run.beginDns("dns_udp"))
            assertEquals(5L, run.finalUsage().bytesReceived)
            assertEquals(2, run.finalUsage().requestsUsed)
            assertEquals(LedgerBalance(100, 5, 5, 17, 33), ledger.totals())
        }
    }

    @Test fun rejectsRepeatedSettlementAndAnUnaffordableAttemptWithoutChangingBalances() {
        TestLedgerDatabase(directory.newFile()).use { db ->
            val ledger = BudgetLedger(db)
            ledger.initialise(24, 2)
            assertNull(ledger.reserve("segment", 25))
            assertEquals(0, ledger.totals().requestsUsed)
            val id = checkNotNull(ledger.reserve("segment", 24))
            for (invalid in listOf(-1L, 25L)) {
                assertThrows(LedgerError::class.java) { ledger.settle(id, invalid) }
                assertEquals(24L, ledger.totals().uncertainBytes)
            }
            ledger.settle(id, 7)
            assertThrows(LedgerError::class.java) { ledger.settle(id, 7) }
            assertThrows(LedgerError::class.java) { ledger.settle(id + 1, 0) }
            val dns = checkNotNull(ledger.reserve("dns_udp", 0))
            assertThrows(LedgerError::class.java) { ledger.settle(dns, 0) }
            assertNull(ledger.reserve("dns_tcp", 0))
            assertEquals(LedgerBalance(24, 2, 2, 7, 0), ledger.totals())
        }
    }

    @Test fun commitsReservationsAtomicallyAcrossConnectionsAndAllowsOnlyOneRunOnTheFile() {
        val file = directory.newFile()
        TestLedgerDatabase(file).use { BudgetLedger(it).initialise(32, 3) }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val reservations = List(2) {
                pool.submit<Long?> {
                    TestLedgerDatabase(file).use { db ->
                        check(start.await(5, TimeUnit.SECONDS))
                        BudgetLedger(db).reserve("segment", 24)
                    }
                }
            }
            start.countDown()
            assertEquals(1, reservations.count { it.get(8, TimeUnit.SECONDS) != null })
        } finally {
            pool.shutdownNow()
        }
        TestLedgerDatabase(file).use { db -> assertEquals(LedgerBalance(32, 3, 1, 0, 24), BudgetLedger(db).totals()) }
        withLedgerLock(file) {
            assertThrows(LedgerError::class.java) { withLedgerLock(file) { error("The ledger was acquired twice.") } }
        }
        assertTrue(withLedgerLock(file) { true })
    }
}

internal class TestLedgerDatabase(file: File) : LedgerDatabase, Closeable {
    private val connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}", Properties().apply {
        setProperty("transaction_mode", "IMMEDIATE")
    })

    override fun execute(sql: String, vararg arguments: Any) {
        connection.prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, argument -> statement.setObject(index + 1, argument) }
            statement.execute()
        }
    }

    override fun row(sql: String): LongArray = connection.createStatement().use { statement ->
        statement.executeQuery(sql).use { result ->
            check(result.next())
            val row = LongArray(result.metaData.columnCount) { result.getLong(it + 1) }
            check(!result.next())
            row
        }
    }

    override fun <T> transaction(action: () -> T): T {
        connection.autoCommit = false
        try {
            return action().also { connection.commit() }
        } catch (error: Exception) {
            connection.rollback()
            throw error
        } finally {
            connection.autoCommit = true
        }
    }

    override fun close() = connection.close()
}
