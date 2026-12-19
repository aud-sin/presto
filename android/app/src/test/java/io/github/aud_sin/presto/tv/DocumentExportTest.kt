package io.github.aud_sin.presto.tv

import io.github.aud_sin.presto.tv.measurement.MeasurementPlan
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocumentExportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun preservesThePlanContractWithoutAPrivateExportCopy() {
        val plan = File(checkNotNull(System.getProperty("presto.contract.fixture"))).let {
            JSONObject(it.readText()).getJSONObject("measurement_plan").toString().byteInputStream().use(MeasurementPlan::read)
        }
        val document = planDocument(plan, Instant.parse("2026-11-30T12:15:37.123Z"), ZoneId.of("Asia/Shanghai"))
        assertEquals("presto-plan-20261130-201537.json", document.name)
        assertEquals("Download/Presto/Plans/", document.folder.path)
        assertEquals(plan, document.contents.byteInputStream().use(MeasurementPlan::read))
    }

    @Test fun requiresAnAcceptedPickerDestinationAndGatesDownloadsByApi() {
        assertFalse(downloadsAvailable(26))
        assertFalse(downloadsAvailable(28))
        assertTrue(downloadsAvailable(29))
        assertTrue(downloadsAvailable(36))
        assertNull(pickerDestination<String>(false, null))
        assertNull(pickerDestination(false, "invalid"))
        assertNull(pickerDestination<String>(true, null))
        assertEquals("destination", pickerDestination(true, "destination"))
    }

    @Test fun publishesOnlyAfterWritingAndReturnsTheProviderLocationAndName() {
        val base = temporary.newFile("presto-20261130-201537.redacted.json").apply { writeText("existing") }
        val newName = "presto-20261130-201537.redacted (1).json"
        val pending = temporary.newFile(".pending")
        val actual = writePendingDocument(
            create = { pending },
            write = { it.writeText("""{"report_type":"presto-redacted"}""") },
            publish = {
                assertEquals("presto-redacted", JSONObject(it.readText()).getString("report_type"))
                assertTrue(it.renameTo(temporary.root.resolve(newName)))
                ExportedFile(newName, ExportFolder.REPORTS.path)
            },
            discard = { error("A published file should remain available.") },
        )
        assertEquals("existing", base.readText())
        assertEquals(ExportedFile(newName, "Download/Presto/Reports/"), actual)
        assertFalse(pending.exists())
    }

    @Test fun cleansUnpublishedFilesOnWriteFailureCancellationOrPublicationFailure() {
        assertThrows(IOException::class.java) {
            writePendingDocument<String>(create = { null }, write = { error("Missing target") },
                publish = { error("Missing target") }, discard = { error("Missing target") })
        }
        val writeFailures = listOf(IOException("Write failed."), CancellationException("Export cancelled."))
        for (error in writeFailures) {
            val pending = temporary.newFile()
            val caught = assertThrows(error.javaClass) {
                writePendingDocument(create = { pending }, write = { it.writeText("partial"); throw error },
                    publish = { error("Incomplete file") }, discard = { assertTrue(it.delete()) })
            }
            assertSame(error, caught)
            assertFalse(pending.exists())
        }
        val pending = temporary.newFile()
        assertThrows(IOException::class.java) {
            writePendingDocument(create = { pending }, write = { it.writeText("body") },
                publish = { throw IOException("Could not publish.") }, discard = { assertTrue(it.delete()) })
        }
        assertFalse(pending.exists())
    }

    @Test fun requiresEvidenceBeforeReportingInsufficientStorage() {
        assertTrue(storageFull(IOException("Could not write.", IOException("write failed: ENOSPC (No space left on device)"))))
        assertFalse(storageFull(IOException("Could not open the export destination.")))
        assertFalse(storageFull(SecurityException("Provider denied access.")))
    }
}
