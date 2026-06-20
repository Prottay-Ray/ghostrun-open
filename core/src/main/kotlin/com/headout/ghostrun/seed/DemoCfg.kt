package com.headout.ghostrun.seed

import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.cfg.CfgEdge
import com.headout.ghostrun.cfg.CfgMethod
import com.headout.ghostrun.cfg.CfgNode
import com.headout.ghostrun.seed.DemoScenario.Branches
import com.headout.ghostrun.seed.DemoScenario.PAYMENT_SERVICE

/**
 * Hand-authored CFG for the demo methods. Every branch node carries BOTH outgoing edges (taken AND
 * untaken) so the plugin can color them and the forker can re-walk the untaken side. Branch ids come
 * from [DemoScenario.Branches] — identical to the ids the seeded trace uses.
 */
object DemoCfg {

    fun bundle(): CfgBundle = CfgBundle(
        repo = DemoScenario.REPO,
        sourceCommitSha = DemoScenario.SOURCE_COMMIT_SHA,
        methods = listOf(initiatePayment(), checkRiskifiedEligibility(), buildEligibleFraudEngines()),
    )

    private fun linear(id: String, label: String, start: Int, end: Int, to: String?) = CfgNode(
        id = id, label = label, sourceFile = PAYMENT_SERVICE, startLine = start, endLine = end,
        outgoing = to?.let { listOf(CfgEdge(it)) } ?: emptyList(),
    )

    private fun branch(
        id: String,
        branchId: String,
        label: String,
        condition: String,
        start: Int,
        end: Int,
        edges: List<CfgEdge>,
    ) = CfgNode(
        id = id, label = label, sourceFile = PAYMENT_SERVICE, startLine = start, endLine = end,
        branchId = branchId, conditionText = condition, outgoing = edges,
    )

    /** Main spine: entry -> card -> PG routing -> txn -> fraud -> 3DS -> charge -> outcome. */
    private fun initiatePayment(): CfgMethod = CfgMethod(
        methodSig = "PaymentService.initiatePayment(req)",
        sourceFile = PAYMENT_SERVICE,
        entryNodeId = "ip_entry",
        nodes = listOf(
            linear("ip_entry", "initiatePayment entry", 237, 262, "ip_updateCard"),
            linear("ip_updateCard", "updateCardAndWalletDetails (BIN lookup)", 266, 267, "ip_redirect"),
            branch(
                "ip_redirect", Branches.PG_ROUTING, "PG routing rule matched?",
                "JexlOperations.evaluateJexlExpression(rule.condition)", 1038, 1052,
                listOf(CfgEdge("ip_insertTxn", "TRUE"), CfgEdge("ip_insertTxn", "FALSE")),
            ),
            linear("ip_insertTxn", "insert payment_transaction (INITIATED)", 276, 304, "ip_prePaymentRisk"),
            linear("ip_prePaymentRisk", "evaluatePrePaymentRisk", 307, 308, "ip_fraudBlock"),
            branch(
                "ip_fraudBlock", Branches.FRAUD_BLOCK, "riskLabel == BLOCK?",
                "fraudAnalysisResponse.riskLabel == RiskLabel.BLOCK", 669, 674,
                listOf(CfgEdge("ip_blocked", "TRUE"), CfgEdge("ip_threeDS", "FALSE")),
            ),
            linear("ip_blocked", "throw GENERIC_FRAUD (blocked)", 670, 673, null),
            linear("ip_threeDS", "getThreeDSAttemptType", 789, 789, "ip_eea"),
            branch(
                "ip_eea", Branches.EEA, "card issuer in EEA?",
                "paymentRequestData?.cardCountry?.isInEEA ?: true", 790, 790,
                listOf(CfgEdge("ip_3ds", "TRUE"), CfgEdge("ip_3ds", "FALSE")),
            ),
            branch(
                "ip_3ds", Branches.THREE_DS, "shouldPerformThreeDS?",
                "!isAlternate && IS_THREE_DS_ENABLED && (isPaymentIssuerInEEA || isRisky)", 793, 797,
                listOf(CfgEdge("ip_createCharge", "PREFER_YES"), CfgEdge("ip_createCharge", "PREFER_NO")),
            ),
            linear("ip_createCharge", "createChargeWithPg", 429, 433, "ip_session"),
            branch(
                "ip_session", Branches.SESSION_VS_DIRECT, "session-based payment?",
                "request.isSessionBasedPayment()", 434, 434,
                listOf(CfgEdge("ip_submitSession", "TRUE"), CfgEdge("ip_createDirect", "FALSE")),
            ),
            linear("ip_submitSession", "submitPaymentSession", 435, 435, "ip_updateTxn"),
            linear("ip_createDirect", "createCharge (Checkout.com)", 437, 440, "ip_updateTxn"),
            linear("ip_updateTxn", "update payment_transaction + log", 325, 342, "ip_success"),
            linear("ip_success", "return charge (SUCCESS)", 323, 323, null),
        ),
    )

    /** Riskified eligibility: amount guard -> classify -> (live | shadow flag). */
    private fun checkRiskifiedEligibility(): CfgMethod = CfgMethod(
        methodSig = "PaymentService.checkRiskifiedEligibility(req, ctx)",
        sourceFile = PAYMENT_SERVICE,
        entryNodeId = "ce_entry",
        nodes = listOf(
            linear("ce_entry", "checkRiskifiedEligibility entry", 727, 731, "ce_amount"),
            branch(
                "ce_amount", Branches.RISKIFIED_AMOUNT, "payableAmount <= 0 or skipped type?",
                "payableAmount <= ZERO || paymentType.isRiskifiedSkippedTransactionType()", 733, 737,
                listOf(CfgEdge("ce_ineligible", "TRUE"), CfgEdge("ce_classify", "FALSE")),
            ),
            branch(
                "ce_classify", Branches.RISKIFIED_CLASSIFY, "classifyRiskifiedCandidate",
                "RiskifiedUtils.classifyRiskifiedCandidate(paymentMethod, cardCountry)", 738, 743,
                listOf(
                    CfgEdge("ce_ineligible", "INELIGIBLE"),
                    CfgEdge("ce_live", "LIVE"),
                    CfgEdge("ce_shadowFlag", "SHADOW"),
                ),
            ),
            linear("ce_ineligible", "RISKIFIED_INELIGIBLE_RESPONSE", 736, 736, null),
            linear("ce_live", "LIVE: RISKIFIED_CALL/HONOUR flags", 745, 754, null),
            branch(
                "ce_shadowFlag", Branches.RISKIFIED_SHADOW_FLAG, "RISKIFIED_SHADOW_MODE_CALL enabled?",
                "internalHelperService.isEnabled(RISKIFIED_SHADOW_MODE_CALL, ctx)", 761, 764,
                listOf(CfgEdge("ce_shadowOn", "TRUE"), CfgEdge("ce_shadowOff", "FALSE")),
            ),
            linear("ce_shadowOn", "Pair(call=true, honour=false)", 764, 764, null),
            linear("ce_shadowOff", "Pair(call=false, honour=false)", 764, 764, null),
        ),
    )

    /** Eligible fraud engines: Watson always; Sift if eligible; Riskified per shadow/live. */
    private fun buildEligibleFraudEngines(): CfgMethod = CfgMethod(
        methodSig = "PaymentService.buildEligibleFraudEngines(req)",
        sourceFile = PAYMENT_SERVICE,
        entryNodeId = "be_entry",
        nodes = listOf(
            linear("be_entry", "Watson added; compute eligibility", 678, 702, "be_sift"),
            branch(
                "be_sift", Branches.SIFT_ELIGIBILITY, "shouldCallSift?",
                "!shouldHonourRiskified && cardCountry !in excluded && shouldCallSift(tourGroupId)", 704, 707,
                listOf(CfgEdge("be_addSift", "TRUE"), CfgEdge("be_skipSift", "FALSE")),
            ),
            linear("be_addSift", "+ SIFT (call + honour)", 705, 706, "be_done"),
            linear("be_skipSift", "skip SIFT", 707, 707, "be_done"),
            linear("be_done", "return EligibleFraudEngines", 717, 717, null),
        ),
    )
}
