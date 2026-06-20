package com.headout.ghostrun.sample

import com.headout.ghostrun.api.GhostRun

/** Self-contained checkout request — no external deps, so the agent can capture it in a unit test. */
data class CheckoutRequest(
    val amount: Int,
    val cardCountry: String,
    val currency: String,
    val bookingId: String = "booking-fixture",
) {
    fun riskBucket(): String = if (amount > 20_000) "high" else "normal"
}

data class CheckoutResult(
    val approved: Boolean,
    val routedTo: String,
    val feeBps: Int,
)

/**
 * A small service with real call depth and a couple of branches, used to prove generic method capture.
 * The entry method [checkout] calls three private helpers so the captured call tree nests.
 */
class SampleCheckoutService {

    fun checkout(request: CheckoutRequest): CheckoutResult {
        GhostRun.add("bookingId", request.bookingId)
        GhostRun.add("cardCountry", request.cardCountry)
        val processor = routeProcessor(request.cardCountry)
        val fee = computeFee(request.amount, request.currency, request.riskBucket())
        val approved = approve(request.amount)
        return CheckoutResult(approved = approved, routedTo = processor, feeBps = fee)
    }

    fun checkoutWithPause(request: CheckoutRequest, pauseMillis: Long): CheckoutResult {
        Thread.sleep(pauseMillis)
        return checkout(request)
    }

    private fun routeProcessor(cardCountry: String): String {
        return if (cardCountry in EEA_COUNTRIES) "adyen-eu" else "adyen-intl"
    }

    private fun computeFee(amount: Int, currency: String, riskBucket: String): Int {
        val base = if (currency == "USD") 150 else 200
        val volumeSurcharge = if (amount > 10_000) 50 else 0
        val riskSurcharge = if (riskBucket == "high") 25 else 0
        return base + volumeSurcharge + riskSurcharge
    }

    private fun approve(amount: Int): Boolean = amount in 1..1_000_000

    companion object {
        private val EEA_COUNTRIES = setOf("FR", "DE", "IT", "ES", "NL")
    }
}
