package com.headout.ghostrun.seed

import com.headout.ghostrun.seed.DemoScenario.Branches
import com.headout.ghostrun.seed.DemoScenario.PAYMENT_SERVICE
import com.headout.ghostrun.store.TraceStore
import com.headout.ghostrun.trace.BranchHit
import com.headout.ghostrun.trace.CallNode
import com.headout.ghostrun.trace.Frame
import com.headout.ghostrun.trace.IoEvent
import com.headout.ghostrun.trace.IoKind
import com.headout.ghostrun.trace.JsonValue
import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.Trace
import com.headout.ghostrun.trace.TraceJsonFile
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.nio.file.Path

/**
 * Hand-authored demo trace — the guaranteed demo data (no capture agent needed). Steps the dramatic
 * slice of `initiatePayment` for the France/UK-card scenario: entry -> card BIN detection -> PG
 * routing -> fraud orchestration (Riskified SHADOW) -> 3DS decision -> Checkout.com charge -> outcome.
 *
 * Every [BranchHit.branchId] is a [DemoScenario.Branches] constant, so it joins 1:1 to a [DemoCfg]
 * node, and every `taken` value equals one of that node's CFG edge labels.
 */
object SeedCheckoutTrace {

    // ---- value helpers ------------------------------------------------------
    private fun str(v: String): JsonValue = JsonPrimitive(v)
    private fun num(v: Number): JsonValue = JsonPrimitive(v)
    private fun bool(v: Boolean): JsonValue = JsonPrimitive(v)

    // ---- I/O snapshots ------------------------------------------------------
    private val binLookup = IoEvent(
        id = 1, kind = IoKind.DB, label = "SELECT card BIN details by bin",
        request = str("SELECT country, scheme, type FROM card_bin WHERE bin = '424242'"),
        response = buildJsonObject {
            put("bin", str("424242")); put("country", str("GB")); put("scheme", str("VISA")); put("type", str("CREDIT"))
        },
    )
    private val pgRoutingData = IoEvent(
        id = 2, kind = IoKind.REDIS, label = "GET ruleEngine:MERCHANT_ENTITY_ROUTING_DATA[CARD]",
        request = str("MERCHANT_ENTITY_ROUTING_DATA:CARD"),
        response = buildJsonObject {
            put("matchedRule", str("EU_NONEEA_CARD -> HEADOUT_INC")); put("routingPercentageSplit", str("HEADOUT_INC:100"))
        },
    )
    private val insertTxn = IoEvent(
        id = 3, kind = IoKind.DB, label = "INSERT payment_transaction (INITIATED)",
        request = buildJsonObject {
            put("amount", num(150)); put("currency", str("EUR")); put("status", str("INITIATED")); put("type", str("BOOKING"))
        },
        response = buildJsonObject { put("paymentTransactionId", num(98765L)) },
    )
    private val shadowFlag = IoEvent(
        id = 4, kind = IoKind.REDIS, label = "GET feature:RISKIFIED_SHADOW_MODE_CALL",
        request = str("RISKIFIED_SHADOW_MODE_CALL{tourGroupId=2104,tourCountry=FR,channel=DESKTOP}"),
        response = bool(true),
    )
    private val siftFlag = IoEvent(
        id = 5, kind = IoKind.REDIS, label = "GET feature:SIFT_CALL[tourGroupId=2104]",
        request = str("SIFT_CALL{tourGroupId=2104}"),
        response = bool(true),
    )
    private val watsonResp = IoEvent(
        id = 6, kind = IoKind.HTTP, label = "POST watson/evaluate",
        request = buildJsonObject { put("amount", num(150)); put("currency", str("EUR")); put("cardCountry", str("GB")) },
        response = buildJsonObject { put("riskLabel", str("APPROVE")); put("score", num(0.12)) },
    )
    private val siftResp = IoEvent(
        id = 7, kind = IoKind.HTTP, label = "POST sift/score",
        request = buildJsonObject { put("itineraryId", num(556677L)); put("amount", num(150)) },
        response = buildJsonObject { put("score", num(0.27)); put("decision", str("ACCEPT")) },
    )
    private val riskifiedResp = IoEvent(
        id = 8, kind = IoKind.HTTP, label = "POST riskified/decide (SHADOW — not honoured)",
        request = buildJsonObject { put("amount", num(150)); put("currency", str("EUR")); put("mode", str("shadow")) },
        response = buildJsonObject { put("status", str("captured")); put("decision", str("allow")); put("honoured", bool(false)) },
    )
    private val chargeOk = IoEvent(
        id = 9, kind = IoKind.HTTP, label = "POST checkout.com/payments",
        request = buildJsonObject {
            put("amount", num(15000)); put("currency", str("EUR")); put("3ds", buildJsonObject { put("enabled", bool(false)) })
        },
        response = buildJsonObject { put("id", str("pay_6dp4w...")); put("status", str("Authorized")); put("approved", bool(true)) },
    )
    private val updateTxn = IoEvent(
        id = 10, kind = IoKind.DB, label = "UPDATE payment_transaction (AUTHORIZED)",
        request = buildJsonObject { put("paymentTransactionId", num(98765L)); put("status", str("AUTHORIZED")) },
        response = buildJsonObject { put("updated", num(1)) },
    )
    private val chargeDeclined = IoEvent(
        id = 9, kind = IoKind.HTTP, label = "POST checkout.com/payments",
        request = buildJsonObject {
            put("amount", num(15000)); put("currency", str("EUR")); put("3ds", buildJsonObject { put("enabled", bool(false)) })
        },
        response = buildJsonObject {
            put("id", str("pay_decl9...")); put("status", str("Declined")); put("approved", bool(false))
            put("response_code", str("20005")); put("response_summary", str("card_declined"))
        },
    )

    // ---- branch decisions ---------------------------------------------------
    private val pgRouting = BranchHit(
        id = 1, branchId = Branches.PG_ROUTING, sourceFile = PAYMENT_SERVICE, line = 1038,
        conditionText = "JexlOperations.evaluateJexlExpression(rule.condition)", taken = "TRUE",
        drivenBy = mapOf("cardCountry" to str("GB"), "tourCountry" to str("FR"), "userPaymentCurrency" to str("EUR")),
    )
    private val riskifiedAmount = BranchHit(
        id = 2, branchId = Branches.RISKIFIED_AMOUNT, sourceFile = PAYMENT_SERVICE, line = 733,
        conditionText = "payableAmount <= 0 || paymentType.isRiskifiedSkippedTransactionType()", taken = "FALSE",
        drivenBy = mapOf("payableAmount" to num(150), "paymentType" to str("BOOKING")),
    )
    private val riskifiedClassify = BranchHit(
        id = 3, branchId = Branches.RISKIFIED_CLASSIFY, sourceFile = PAYMENT_SERVICE, line = 738,
        conditionText = "RiskifiedUtils.classifyRiskifiedCandidate(paymentMethod, cardCountry)", taken = "SHADOW",
        drivenBy = mapOf("paymentMethod" to str("CC_DC_CHECKOUT"), "cardCountry" to str("GB")),
    )
    private val riskifiedShadow = BranchHit(
        id = 4, branchId = Branches.RISKIFIED_SHADOW_FLAG, sourceFile = PAYMENT_SERVICE, line = 761,
        conditionText = "internalHelperService.isEnabled(RISKIFIED_SHADOW_MODE_CALL, ctx)", taken = "TRUE",
        drivenBy = mapOf("RISKIFIED_SHADOW_MODE_CALL" to bool(true)),
    )
    private val siftEligibility = BranchHit(
        id = 5, branchId = Branches.SIFT_ELIGIBILITY, sourceFile = PAYMENT_SERVICE, line = 704,
        conditionText = "!shouldHonourRiskified && cardCountry !in excluded && shouldCallSift(tourGroupId)", taken = "TRUE",
        drivenBy = mapOf("shouldHonourRiskified" to bool(false), "cardCountry" to str("GB"), "shouldCallSift" to bool(true)),
    )
    private val fraudBlockAllow = BranchHit(
        id = 6, branchId = Branches.FRAUD_BLOCK, sourceFile = PAYMENT_SERVICE, line = 669,
        conditionText = "fraudAnalysisResponse.riskLabel == RiskLabel.BLOCK", taken = "FALSE",
        drivenBy = mapOf("riskLabel" to str("APPROVE"), "isRiskyTransaction" to bool(false)),
    )
    private val eeaFalse = BranchHit(
        id = 7, branchId = Branches.EEA, sourceFile = PAYMENT_SERVICE, line = 790,
        conditionText = "paymentRequestData?.cardCountry?.isInEEA ?: true", taken = "FALSE",
        drivenBy = mapOf("cardCountry" to str("GB"), "isInEEA" to bool(false)),
    )
    private val threeDsNo = BranchHit(
        id = 8, branchId = Branches.THREE_DS, sourceFile = PAYMENT_SERVICE, line = 793,
        conditionText = "!isAlternate && IS_THREE_DS_ENABLED && (isPaymentIssuerInEEA || isRisky)", taken = "PREFER_NO",
        drivenBy = mapOf(
            "isPaymentIssuerInEEA" to bool(false), "isRisky" to bool(false),
            "IS_THREE_DS_ENABLED" to bool(true), "isAlternatePaymentMethod" to bool(false),
        ),
    )
    private val sessionDirect = BranchHit(
        id = 9, branchId = Branches.SESSION_VS_DIRECT, sourceFile = PAYMENT_SERVICE, line = 434,
        conditionText = "request.isSessionBasedPayment()", taken = "FALSE",
        drivenBy = mapOf("isSessionBasedPayment" to bool(false)),
    )

    private fun successFrames(): List<Frame> = listOf(
        Frame(0, PAYMENT_SERVICE, 237, "PaymentService.initiatePayment(req)", locals = mapOf(
            "paymentMethod" to str("CC_DC_CHECKOUT"), "paymentGateway" to str("CHECKOUT_DOT_COM"),
            "payableAmount" to num(150), "currency" to str("EUR"), "tourCountry" to str("FR"),
            "channel" to str("DESKTOP"), "itineraryId" to num(556677L), "paymentType" to str("BOOKING"),
        )),
        Frame(1, PAYMENT_SERVICE, 266, "PaymentService.updateCardAndWalletDetails(req, auth)", ioRef = binLookup.id,
            locals = mapOf("bin" to str("424242"), "cardCountry" to str("GB"), "cardScheme" to str("VISA"), "cardType" to str("CREDIT"))),
        Frame(2, PAYMENT_SERVICE, 1038, "PaymentService.fetchPGMerchantEntityFromRuleEngine(req)", ioRef = pgRoutingData.id, branchRef = pgRouting.id,
            locals = mapOf("cardCountry" to str("GB"), "tourCountry" to str("FR"), "merchantEntity" to str("HEADOUT_INC"))),
        Frame(3, PAYMENT_SERVICE, 276, "PaymentService.initiatePayment(req)", ioRef = insertTxn.id,
            locals = mapOf("paymentTransactionId" to num(98765L), "status" to str("INITIATED"))),
        Frame(4, PAYMENT_SERVICE, 678, "PaymentService.buildEligibleFraudEngines(req)",
            locals = mapOf("fraudEnginesCall" to buildJsonArray { add(str("WATSON")) }, "tourGroupId" to num(2104))),
        Frame(5, PAYMENT_SERVICE, 733, "PaymentService.checkRiskifiedEligibility(req, ctx)", branchRef = riskifiedAmount.id,
            locals = mapOf("payableAmount" to num(150))),
        Frame(6, PAYMENT_SERVICE, 738, "PaymentService.checkRiskifiedEligibility(req, ctx)", branchRef = riskifiedClassify.id,
            locals = mapOf("candidateType" to str("SHADOW"), "cardCountry" to str("GB"))),
        Frame(7, PAYMENT_SERVICE, 761, "PaymentService.checkRiskifiedEligibility(req, ctx)", ioRef = shadowFlag.id, branchRef = riskifiedShadow.id,
            locals = mapOf("isShadowFlagEnabled" to bool(true), "shouldCall" to bool(true), "shouldHonour" to bool(false))),
        Frame(8, PAYMENT_SERVICE, 704, "PaymentService.buildEligibleFraudEngines(req)", ioRef = siftFlag.id, branchRef = siftEligibility.id,
            locals = mapOf("shouldCallSift" to bool(true), "fraudEnginesCall" to buildJsonArray { add(str("WATSON")); add(str("SIFT")); add(str("RISKIFIED")) })),
        Frame(9, PAYMENT_SERVICE, 663, "FraudFacade.evaluatePaymentRisk(req, engines, txnId)", ioRef = watsonResp.id,
            locals = mapOf("engine" to str("WATSON"), "riskLabel" to str("APPROVE"))),
        Frame(10, PAYMENT_SERVICE, 663, "FraudFacade.evaluatePaymentRisk(req, engines, txnId)", ioRef = siftResp.id,
            locals = mapOf("engine" to str("SIFT"), "siftScore" to num(0.27))),
        Frame(11, PAYMENT_SERVICE, 663, "FraudFacade.evaluatePaymentRisk(req, engines, txnId)", ioRef = riskifiedResp.id,
            locals = mapOf("engine" to str("RISKIFIED"), "mode" to str("shadow"), "honoured" to bool(false))),
        Frame(12, PAYMENT_SERVICE, 669, "PaymentService.evaluatePrePaymentRisk(req, txnId)", branchRef = fraudBlockAllow.id,
            locals = mapOf("riskLabel" to str("APPROVE"), "isRiskyTransaction" to bool(false))),
        Frame(13, PAYMENT_SERVICE, 790, "PaymentService.getThreeDSAttemptType(req, isRisky)", branchRef = eeaFalse.id,
            locals = mapOf("cardCountry" to str("GB"), "isPaymentIssuerInEEA" to bool(false))),
        Frame(14, PAYMENT_SERVICE, 793, "PaymentService.getThreeDSAttemptType(req, isRisky)", branchRef = threeDsNo.id,
            locals = mapOf("shouldPerformThreeDS" to bool(false), "threeDSAttemptType" to str("PREFER_NO"))),
        Frame(15, PAYMENT_SERVICE, 434, "PaymentService.createChargeWithPg(req, auth)", branchRef = sessionDirect.id,
            locals = mapOf("isSessionBasedPayment" to bool(false))),
        Frame(16, PAYMENT_SERVICE, 437, "PaymentService.createChargeWithPg(req, auth)", ioRef = chargeOk.id,
            locals = mapOf("paymentId" to str("pay_6dp4w..."), "status" to str("Authorized"))),
        Frame(17, PAYMENT_SERVICE, 325, "PaymentService.initiatePayment(req)", ioRef = updateTxn.id,
            locals = mapOf("status" to str("AUTHORIZED"))),
        Frame(18, PAYMENT_SERVICE, 323, "PaymentService.initiatePayment(req)",
            locals = mapOf("outcome" to str("SUCCESS"), "paymentId" to str("pay_6dp4w..."))),
    )

    private fun callTree(): List<CallNode> = listOf(
        CallNode(0, "PaymentService.initiatePayment(req)", children = listOf(
            CallNode(1, "PaymentService.updateCardAndWalletDetails(req, auth)"),
            CallNode(2, "PaymentService.fetchPGMerchantEntityFromRuleEngine(req)"),
            CallNode(12, "PaymentService.evaluatePrePaymentRisk(req, txnId)", children = listOf(
                CallNode(4, "PaymentService.buildEligibleFraudEngines(req)", children = listOf(
                    CallNode(5, "PaymentService.checkRiskifiedEligibility(req, ctx)"),
                )),
                CallNode(9, "FraudFacade.evaluatePaymentRisk(req, engines, txnId)"),
            )),
            CallNode(13, "PaymentService.getThreeDSAttemptType(req, isRisky)"),
            CallNode(15, "PaymentService.createChargeWithPg(req, auth)"),
        )),
    )

    private val allBranches = listOf(
        pgRouting, riskifiedAmount, riskifiedClassify, riskifiedShadow,
        siftEligibility, fraudBlockAllow, eeaFalse, threeDsNo, sessionDirect,
    )

    /** The happy-path demo trace. */
    fun success(): Trace = Trace(
        requestId = DemoScenario.REQUEST_ID_SUCCESS,
        repo = DemoScenario.REPO,
        sourceCommitSha = DemoScenario.SOURCE_COMMIT_SHA,
        startedAt = 1_718_600_000_000L,
        outcome = Outcome.Success,
        frames = successFrames(),
        callTree = callTree(),
        branches = allBranches,
        io = listOf(binLookup, pgRoutingData, insertTxn, shadowFlag, siftFlag, watsonResp, siftResp, riskifiedResp, chargeOk, updateTxn),
    )

    /**
     * ERROR variant for the RCA beat: identical flow up to the charge, then Checkout.com declines
     * the card. Same fraud/3DS decisions (so "why didn't Riskified block?" still answers from the
     * shadow flag), failure attributed to the gateway I/O at frame 16.
     */
    fun error(): Trace {
        val frames = successFrames().take(17).toMutableList()
        frames[16] = frames[16].copy(ioRef = chargeDeclined.id, locals = mapOf("status" to str("Declined"), "responseCode" to str("20005")))
        return Trace(
            requestId = DemoScenario.REQUEST_ID_ERROR,
            repo = DemoScenario.REPO,
            sourceCommitSha = DemoScenario.SOURCE_COMMIT_SHA,
            startedAt = 1_718_600_500_000L,
            outcome = Outcome.Error(message = "Checkout.com declined charge: card_declined (20005)", atFrameId = 16),
            frames = frames,
            callTree = callTree(),
            branches = allBranches,
            io = listOf(binLookup, pgRoutingData, insertTxn, shadowFlag, siftFlag, watsonResp, siftResp, riskifiedResp, chargeDeclined),
        )
    }
}

/**
 * Seed runner: write the success + error traces to Mongo, each with its request-local CFG slice embedded,
 * and export offline JSON copies (the network-blip fallback). Run via `./gradlew :core:seed`.
 */
fun main() {
    val cfg = DemoCfg.bundle()
    val successBase = SeedCheckoutTrace.success()
    val errorBase = SeedCheckoutTrace.error()
    val success = successBase.copy(cfg = cfg.sliceFor(successBase.branches.mapTo(LinkedHashSet()) { it.branchId }))
    val error = errorBase.copy(cfg = cfg.sliceFor(errorBase.branches.mapTo(LinkedHashSet()) { it.branchId }))

    TraceStore().use { it.save(success); it.save(error) }
    println("✓ wrote traces [${success.requestId}, ${error.requestId}] with embedded CFG slices to Mongo")

    // Export offline copies to: (a) build/ for inspection and (b) ~/.ghostrun — the plugin's
    // documented local cache, found regardless of the IDE's working directory.
    val targets = listOf(
        Path.of("build", "demo-export"),
        Path.of(System.getProperty("user.home"), ".ghostrun"),
    )
    targets.forEach { outDir ->
        TraceJsonFile.export(success, outDir.resolve("${success.requestId}.json"))
        TraceJsonFile.export(error, outDir.resolve("${error.requestId}.json"))
        println("✓ exported offline copies to $outDir")
    }
}
