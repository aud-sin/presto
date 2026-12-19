package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPageFocusTest {
    @Test fun diagnosticsBackReturnsToTheDetailsEntry() {
        val summary = DiagnosticsPage.DETAILS.backDestination()
        assertEquals(DiagnosticsPage.SUMMARY, summary)
        assertNull(summary?.backDestination())
        assertEquals(R.string.bench_back, DiagnosticsPage.DETAILS.initialFocus)
        val requests = mutableListOf<Int>()
        val focus = TvPageFocus()
        focus.record(R.string.diagnostics_details)
        focus.register(R.string.diagnostics_details) { requests.add(R.string.diagnostics_details) }
        assertTrue(focus.restore(summary?.initialFocus))
        assertEquals(listOf(R.string.diagnostics_details), requests)
    }

    @Test fun resultFocusReturnsToTheSameProfileInTheSameGroupAndFamily() {
        val focus = TvPageFocus()
        val invoking = ResultRowFocus("test", 6, "fixture/udp/4")
        val first = invoking.copy(group = "control", family = 4)
        val otherFamily = invoking.copy(family = 4)
        val requests = mutableListOf<ResultRowFocus>()
        val original = { requests.add(invoking) }
        focus.register(invoking, original)
        focus.record(invoking)
        focus.unregister(invoking, original)
        for (row in listOf(first, otherFamily, invoking)) focus.register(row) { requests.add(row) }

        assertTrue(focus.restorePrevious())
        focus.reset()
        assertFalse(focus.restorePrevious())
        assertTrue(focus.restore(first))
        assertEquals(listOf(invoking, first), requests)
    }

    @Test fun preferredSettingsActionIsUsedOnEntryAndTheInvokingRowOnReturn() {
        val page = TvPageFocus()
        val requests = mutableListOf<Any>()
        page.register("restore") { requests.add("restore") }
        page.register(BenchmarkPageId.PROGRAMME) { requests.add(BenchmarkPageId.PROGRAMME) }
        page.register(BenchmarkPageId.PARAMETERS) { requests.add(BenchmarkPageId.PARAMETERS) }
        assertTrue(page.restore(BenchmarkPageId.PROGRAMME))
        page.record(BenchmarkPageId.PARAMETERS)
        assertTrue(page.restore(BenchmarkPageId.PROGRAMME))
        assertEquals(listOf<Any>(BenchmarkPageId.PROGRAMME, BenchmarkPageId.PARAMETERS), requests)
    }

    @Test fun firstEntryAndDrawerDismissalUseTheActualConfigurationControl() {
        val page = TvPageFocus()
        val requests = mutableListOf<BenchmarkPageId>()
        for (control in listOf(BenchmarkPageId.DNS, BenchmarkPageId.NETWORK, BenchmarkPageId.ADVANCED)) {
            page.register(control) { requests.add(control) }
        }

        assertTrue(page.restore())
        assertEquals(listOf(BenchmarkPageId.DNS), requests)

        page.record(BenchmarkPageId.NETWORK)
        assertTrue(page.restore())
        assertEquals(listOf(BenchmarkPageId.DNS, BenchmarkPageId.NETWORK), requests)
    }

    @Test fun restoresTheInvokingControlAfterItsPageIsRecreated() {
        val page = TvPageFocus()
        val requests = mutableListOf<String>()
        val original = { requests.add("original") }
        page.register(BenchmarkPageId.PROGRAMME, original)
        page.record(BenchmarkPageId.PROGRAMME)
        page.unregister(BenchmarkPageId.PROGRAMME, original)
        assertFalse(page.restorePrevious())

        page.register("back") { requests.add("back") }
        page.register(BenchmarkPageId.PROGRAMME) { requests.add("recreated") }
        assertTrue(page.restorePrevious())
        assertEquals(listOf("recreated"), requests)
    }

    @Test fun missingOrUnavailableControlsFallBackToAnAvailableAction() {
        val page = TvPageFocus()
        val requests = mutableListOf<String>()
        val dns = { requests.add("dns") }
        page.register(BenchmarkPageId.DNS, dns)
        page.register(BenchmarkPageId.NETWORK) { requests.add("network") }
        page.record(BenchmarkPageId.DNS)
        page.unregister(BenchmarkPageId.DNS, dns)
        assertTrue(page.restore())
        assertEquals(listOf("network"), requests)

        page.register(BenchmarkPageId.DNS) { false }
        assertTrue(page.restore())
        assertEquals(listOf("network", "network"), requests)
    }

    @Test fun advancedDnsRestorationWaitsForTheValidServiceOrReturningProfile() {
        val page = TvPageFocus()
        val requests = mutableListOf<String>()
        val service = "service"
        val profile = "profile"
        val done = "done"
        val available = listOf(service, profile, done)
        page.register(done) { requests.add(done) }
        assertFalse(page.restoreAvailable(service, available))
        page.register(service) { requests.add(service) }
        assertTrue(page.restoreAvailable(service, available))

        page.record(profile)
        assertFalse(page.restoreAvailable(service, available))
        page.register(profile) { requests.add(profile) }
        assertTrue(page.restoreAvailable(service, available))
        assertTrue(page.restoreAvailable(service, listOf(service, done)))
        assertTrue(page.restoreAvailable(done, listOf(done)))
        assertEquals(listOf(service, profile, service, done), requests)
    }
}
