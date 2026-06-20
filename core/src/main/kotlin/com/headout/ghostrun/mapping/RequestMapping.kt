package com.headout.ghostrun.mapping

import kotlinx.serialization.Serializable

/**
 * One Mongo document per requestId, used to resolve business identifiers back to requests.
 *
 * Example:
 * {
 *   "_id": "req-123",
 *   "identifiers": {
 *     "bookingId": ["booking-1"],
 *     "paymentId": ["pay-1"]
 *   }
 * }
 */
@Serializable
data class RequestMapping(
    val requestId: String,
    val repo: String,
    val sourceCommitSha: String,
    val startedAt: Long,
    val updatedAt: Long,
    val identifiers: Map<String, List<String>>,
) {
    companion object {
        private val KEY = Regex("[A-Za-z0-9_-]{1,80}")

        fun isValidKey(key: String): Boolean = KEY.matches(key)
    }
}
