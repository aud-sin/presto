package io.github.aud_sin.presto.tv.measurement

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasurementTest {
    private val fixture = JSONObject(File(System.getProperty("presto.contract.fixture")!!).readText())

    @Test fun deterministicCandidateOrder() {
        val vector = fixture.getJSONObject("ordering")
        val items = vector.getJSONArray("items").strings()
        val seed = vector.getLong("seed")
        val round = vector.getInt("round")
        val scope = vector.getString("scope")
        assertEquals(vector.getJSONArray("random").strings(), orderCandidates(items, CandidateOrder.RANDOM, seed, round, scope))
        assertEquals(vector.getJSONArray("alternating").strings(), orderCandidates(items, CandidateOrder.ALTERNATING, seed, round, scope))
        assertEquals(items, orderCandidates(items, CandidateOrder.ALTERNATING, seed, round - 1, scope))
        assertEquals(items, orderCandidates(items, CandidateOrder.LISTED, seed, round, scope))
    }

    @Test fun wholeFamilyAdmissionUsesTheObjectCap() {
        val vector = fixture.getJSONObject("round_budget")
        val cap = vector.getLong("object_cap_bytes")
        val jobs = List<Long?>(vector.getInt("unique_jobs")) { null }
        val bytes = vector.getLong("bytes_required")
        val requests = vector.getInt("requests_required")
        assertEquals(FamilyAdmission(bytes, requests, true), admitFamily(jobs, cap, bytes, requests))
        assertEquals(FamilyAdmission(bytes, requests, false), admitFamily(jobs, cap, bytes - 1, requests))
        assertFalse(admitFamily(jobs, cap, bytes, requests - 1).admitted)
        assertFalse(admitFamily(jobs, cap, bytes, requests, alreadyBudgetCut = true).admitted)
    }

    @Test fun validRangesUseTheirDeclaredLength() {
        val vector = fixture.getJSONObject("round_budget")
        val cap = vector.getLong("object_cap_bytes")
        val range = vector.getLong("complete_bytes_per_job")
        assertEquals(FamilyAdmission(cap + range, 2, true), admitFamily(listOf(null, range, cap + 1), cap, cap + range, 2))
    }

    @Test fun hashesPayloadWithSha256() {
        val vector = fixture.getJSONObject("sha256")
        assertEquals(vector.getString("digest"), sha256(vector.getString("payload_ascii").toByteArray(Charsets.US_ASCII)))
    }

    @Test fun computesRatioAndOnTimeDelivery() {
        val vector = fixture.getJSONObject("delivery")
        val duration = vector.getDouble("duration_seconds")
        val result = segmentDelivery(vector.getDouble("completion_seconds"), duration, complete = true)
        assertEquals(vector.getDouble("ratio"), result.ratio!!, 0.0)
        assertEquals(vector.getBoolean("on_time"), result.onTime)
        assertTrue(segmentDelivery(duration, duration, complete = true).onTime)
        assertFalse(segmentDelivery(duration + 0.01, duration, complete = true).onTime)
        val partial = segmentDelivery(0.1, duration, complete = false)
        assertNull(partial.ratio)
        assertFalse(partial.onTime)
    }

    private fun JSONArray.strings(): List<String> = List(length(), ::getString)
}
