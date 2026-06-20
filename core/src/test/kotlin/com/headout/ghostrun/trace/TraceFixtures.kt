package com.headout.ghostrun.trace

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * A small but representative trace for tests: a slice of the France/UK-card checkout scenario,
 * with a nested DB row, a Redis flag, a fraud-API response, and a couple of branch decisions.
 * Phase 1 replaces this with the full hand-authored seed.
 */
object TraceFixtures {

    fun sampleTrace(): Trace {
        val eeaBranch = BranchHit(
            id = 1,
            branchId = BranchId.of("PaymentService.kt", 790, "if"),
            sourceFile = "PaymentService.kt",
            line = 790,
            conditionText = "cardCountry.isInEEA",
            taken = "FALSE",
            drivenBy = mapOf("cardCountry" to JsonPrimitive("GB")),
        )
        val fraudBlockBranch = BranchHit(
            id = 2,
            branchId = BranchId.of("PaymentService.kt", 669, "if"),
            sourceFile = "PaymentService.kt",
            line = 669,
            conditionText = "fraudDecision == BLOCK",
            taken = "FALSE",
            drivenBy = mapOf("fraudDecision" to JsonPrimitive("ALLOW")),
        )

        val binLookup = IoEvent(
            id = 1,
            kind = IoKind.DB,
            label = "SELECT card BIN by id",
            request = JsonPrimitive("SELECT country FROM card_bin WHERE bin = '424242'"),
            response = JsonObject(mapOf("bin" to JsonPrimitive("424242"), "country" to JsonPrimitive("GB"))),
        )
        val redisFlag = IoEvent(
            id = 2,
            kind = IoKind.REDIS,
            label = "GET flag:RISKIFIED_SHADOW_MODE_CALL",
            request = JsonPrimitive("RISKIFIED_SHADOW_MODE_CALL"),
            response = JsonPrimitive(true),
        )
        val riskifiedResp = IoEvent(
            id = 3,
            kind = IoKind.HTTP,
            label = "POST riskified/decide",
            request = buildJsonObject {
                put("amount", JsonPrimitive(150))
                put("currency", JsonPrimitive("EUR"))
            },
            response = buildJsonObject {
                put("status", JsonPrimitive("captured"))
                put("decision", JsonPrimitive("allow"))
            },
        )

        val frames = listOf(
            Frame(
                id = 0,
                sourceFile = "PaymentService.kt",
                line = 434,
                methodSig = "PaymentService.initiatePayment(req)",
                locals = mapOf(
                    "amount" to JsonPrimitive(150),
                    "currency" to JsonPrimitive("EUR"),
                    "items" to buildJsonArray { add(JsonPrimitive("FR-tour")) },
                ),
            ),
            Frame(
                id = 1,
                sourceFile = "PaymentService.kt",
                line = 790,
                methodSig = "PaymentService.initiatePayment(req)",
                locals = mapOf("cardCountry" to JsonPrimitive("GB")),
                ioRef = binLookup.id,
                branchRef = eeaBranch.id,
            ),
            Frame(
                id = 2,
                sourceFile = "PaymentService.kt",
                line = 669,
                methodSig = "PaymentService.runFraudOrchestration(ctx)",
                locals = mapOf("fraudDecision" to JsonPrimitive("ALLOW")),
                ioRef = riskifiedResp.id,
                branchRef = fraudBlockBranch.id,
            ),
        )

        return Trace(
            requestId = "demo-fr-uk-card-0001",
            repo = "wall-street",
            sourceCommitSha = "62efcf97deadbeef0000000000000000deadbeef",
            startedAt = 1_718_600_000_000L,
            outcome = Outcome.Success,
            frames = frames,
            callTree = listOf(
                CallNode(
                    entryFrameId = 0,
                    methodSig = "PaymentService.initiatePayment(req)",
                    children = listOf(
                        CallNode(entryFrameId = 2, methodSig = "PaymentService.runFraudOrchestration(ctx)"),
                    ),
                ),
            ),
            branches = listOf(eeaBranch, fraudBlockBranch),
            io = listOf(binLookup, redisFlag, riskifiedResp),
        )
    }

    fun errorVariant(): Trace {
        val base = sampleTrace()
        return base.copy(
            requestId = "demo-fr-uk-card-err-0001",
            outcome = Outcome.Error(message = "Checkout gateway timeout", atFrameId = 2),
        )
    }

    // Touch types so unused-import lint never trips while keeping fixtures expressive.
    @Suppress("unused")
    private val typeAnchors = listOf(JsonArray(emptyList()), JsonObject(emptyMap()))
}
