package com.headout.ghostrun.seed

import com.headout.ghostrun.trace.BranchId

/**
 * Single source of truth for the demo scenario: France tour, UK-issued (non-EEA) card, EUR 150,
 * CARD via Checkout.com, BOOKING. Both the seeded trace and the hand-authored CFG reference these
 * same constants so `BranchHit.branchId` and CFG node ids join 1:1 by construction.
 *
 * `sourceCommitSha` pins to the wall-street commit the demo is captured against (current
 * `ft-webhook-card` HEAD). `PaymentService.kt` is byte-identical on `origin/main`, so line numbers
 * are stable; update this single constant if you re-capture against a different commit.
 */
object DemoScenario {
    const val REPO = "wall-street"
    const val SOURCE_COMMIT_SHA = "62efcf97f1c906b07b806415310bf9c3d8351516"

    const val REQUEST_ID_SUCCESS = "ghostrun-demo-checkout-success"
    const val REQUEST_ID_ERROR = "ghostrun-demo-checkout-error"

    const val PAYMENT_SERVICE = "PaymentService.kt"

    /** Branch ids, built through the one stable scheme. Reused verbatim by trace + CFG. */
    object Branches {
        // PG routing rule engine (JEXL): PaymentService.kt:1038-1052
        val PG_ROUTING = BranchId.of(PAYMENT_SERVICE, 1038, "if")

        // Riskified payable-amount guard (amount <= 0 -> ineligible): PaymentService.kt:733
        val RISKIFIED_AMOUNT = BranchId.of(PAYMENT_SERVICE, 733, "if")

        // Riskified candidate classification (when): PaymentService.kt:738-766
        val RISKIFIED_CLASSIFY = BranchId.of(PAYMENT_SERVICE, 738, "when")

        // Riskified shadow-mode flag: PaymentService.kt:761
        val RISKIFIED_SHADOW_FLAG = BranchId.of(PAYMENT_SERVICE, 761, "if")

        // Sift eligibility: PaymentService.kt:700-704
        val SIFT_ELIGIBILITY = BranchId.of(PAYMENT_SERVICE, 704, "if")

        // Fraud BLOCK decision: PaymentService.kt:669
        val FRAUD_BLOCK = BranchId.of(PAYMENT_SERVICE, 669, "if")

        // EEA card-issuer check: PaymentService.kt:790
        val EEA = BranchId.of(PAYMENT_SERVICE, 790, "if")

        // 3DS enforcement (when): PaymentService.kt:793-796
        val THREE_DS = BranchId.of(PAYMENT_SERVICE, 793, "when")

        // Session vs direct charge: PaymentService.kt:434
        val SESSION_VS_DIRECT = BranchId.of(PAYMENT_SERVICE, 434, "if")
    }
}
