package com.headout.ghostrun.seed

import com.headout.ghostrun.counterfactual.PredicateRules
import com.headout.ghostrun.seed.DemoScenario.Branches
import com.headout.ghostrun.trace.JsonValue
import kotlinx.serialization.json.JsonPrimitive

/**
 * Hand-authored predicate rules for the demo branches — the counterpart to [DemoCfg]. Encodes which
 * captured values each branch depends on, and recomputes the decisions we can determine cleanly
 * (EEA issuer check, 3DS enforcement, Riskified amount guard, shadow-mode flag). Branches whose logic
 * is opaque (PG-routing JEXL, Riskified classification, Sift exclusion list) declare their inputs but
 * return `null` from [evaluate] so the forker honestly reports them as UNKNOWN when touched.
 */
object DemoPredicateRules : PredicateRules {

    private val inputs: Map<String, Set<String>> = mapOf(
        Branches.PG_ROUTING to setOf("cardCountry", "tourCountry", "userPaymentCurrency"),
        Branches.RISKIFIED_AMOUNT to setOf("payableAmount", "paymentType"),
        Branches.RISKIFIED_CLASSIFY to setOf("paymentMethod", "cardCountry"),
        Branches.RISKIFIED_SHADOW_FLAG to setOf("RISKIFIED_SHADOW_MODE_CALL"),
        Branches.SIFT_ELIGIBILITY to setOf("shouldHonourRiskified", "cardCountry", "shouldCallSift"),
        Branches.FRAUD_BLOCK to setOf("riskLabel", "isRiskyTransaction"),
        Branches.EEA to setOf("cardCountry", "isPaymentIssuerInEEA"),
        Branches.THREE_DS to setOf(
            "cardCountry", "isPaymentIssuerInEEA", "isRisky",
            "IS_THREE_DS_ENABLED", "isAlternatePaymentMethod",
        ),
        Branches.SESSION_VS_DIRECT to setOf("isSessionBasedPayment"),
    )

    override fun inputKeys(branchId: String): Set<String> = inputs[branchId].orEmpty()

    override fun evaluate(branchId: String, values: Map<String, JsonValue>): String? {
        return when (branchId) {
            Branches.EEA -> bool(PredicateRules.isInEEA(string(values["cardCountry"])))

            Branches.THREE_DS -> {
                val inEea = boolOf(values["isPaymentIssuerInEEA"])
                    ?: PredicateRules.isInEEA(string(values["cardCountry"]))
                val isRisky = boolOf(values["isRisky"]) ?: false
                val enabled = boolOf(values["IS_THREE_DS_ENABLED"]) ?: true
                val alternate = boolOf(values["isAlternatePaymentMethod"]) ?: false
                if (!alternate && enabled && (inEea || isRisky)) "PREFER_YES" else "PREFER_NO"
            }

            Branches.RISKIFIED_AMOUNT -> doubleOf(values["payableAmount"])?.let { bool(it <= 0.0) }

            Branches.RISKIFIED_SHADOW_FLAG -> boolOf(values["RISKIFIED_SHADOW_MODE_CALL"])?.let { bool(it) }

            // Opaque branches: inputs known, decision not determinable from the trace alone.
            else -> null
        }
    }

    private fun bool(b: Boolean) = if (b) "TRUE" else "FALSE"
    private fun string(v: JsonValue?): String? = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: (v as? JsonPrimitive)?.content
    private fun boolOf(v: JsonValue?): Boolean? = (v as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
    private fun doubleOf(v: JsonValue?): Double? = (v as? JsonPrimitive)?.content?.toDoubleOrNull()
}
