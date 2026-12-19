package io.github.aud_sin.presto.tv.measurement

import java.security.MessageDigest

internal enum class CandidateOrder { LISTED, ALTERNATING, RANDOM }

internal fun <T> orderCandidates(
    items: List<T>, order: CandidateOrder, seed: Long, round: Int, scope: String,
): List<T> = when (order) {
    CandidateOrder.LISTED -> items.toList()
    CandidateOrder.ALTERNATING -> if (round % 2 == 0) items.reversed() else items.toList()
    // Fixed-width lowercase hexadecimal sorts in the same order as unsigned digest bytes.
    CandidateOrder.RANDOM -> items
        .mapIndexed { index, item -> sha256("presto-v1\n$seed\n$round\n$scope\n$index".encodeToByteArray()) to item }
        .sortedBy { it.first }
        .map { it.second }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

internal data class FamilyAdmission(val requiredBytes: Long, val requiredRequests: Int, val admitted: Boolean)

internal fun admitFamily(
    uniqueJobRangeLengths: List<Long?>,
    objectCap: Long,
    remainingBytes: Long,
    remainingRequests: Int,
    alreadyBudgetCut: Boolean = false,
): FamilyAdmission {
    val requestCaps = uniqueJobRangeLengths.mapNotNull { range ->
        (range ?: objectCap).takeIf { it <= objectCap }
    }
    val bytes = requestCaps.fold(0L, Math::addExact)
    val requests = requestCaps.size
    return FamilyAdmission(bytes, requests, !alreadyBudgetCut && bytes <= remainingBytes && requests <= remainingRequests)
}

internal data class Delivery(val ratio: Double?, val onTime: Boolean)

internal fun segmentDelivery(elapsedSeconds: Double, durationSeconds: Double, complete: Boolean): Delivery {
    val ratio = if (complete && durationSeconds > 0.0) elapsedSeconds / durationSeconds else null
    return Delivery(ratio, ratio != null && ratio <= 1.0)
}
