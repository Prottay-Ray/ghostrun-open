package com.headout.ghostrun.trace

import com.headout.ghostrun.cfg.CfgBundle
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * A captured variable / I/O value. Arbitrary nested JSON.
 *
 * We alias kotlinx's [JsonElement] so values serialize to *natural* JSON
 * (a string is `"abc"`, a number is `3`, an object is `{...}`) rather than a
 * tagged/discriminated shape. This keeps the persisted Mongo document
 * human-readable and lossless. See [TraceJson] for the (de)serialization rules.
 */
typealias JsonValue = JsonElement

/**
 * One Mongo document per request, `_id == requestId`. Document-shaped and nested.
 *
 * Two contracts are baked in here and reused by every later phase:
 *  - **Source-version pinning:** [repo] + [sourceCommitSha] let the plugin confirm
 *    the open project matches the captured source before it highlights line numbers.
 *  - **Branch identity:** every [BranchHit.branchId] joins 1:1 to a CFG node id via
 *    the stable scheme in [BranchId]. That join is what the counterfactual forker re-walks.
 */
@Serializable
data class Trace(
    val requestId: String,            // _id
    val repo: String,                 // repo identifier, e.g. "wall-street"
    val sourceCommitSha: String,      // git SHA of captured source; replay verifies the open IDE matches
    val startedAt: Long,
    val outcome: Outcome,
    val frames: List<Frame>,          // ordered execution timeline (the "tape")
    val callTree: List<CallNode>,     // method call hierarchy (for the call-stack panel)
    val branches: List<BranchHit>,    // branch decisions taken
    val io: List<IoEvent>,            // DB / Redis / HTTP boundary snapshots
    val cfg: CfgBundle? = null,       // request-local CFG slice needed by replay/counterfactual UI
)

@Serializable
sealed interface Outcome {
    @Serializable
    @SerialName("SUCCESS")
    data object Success : Outcome

    @Serializable
    @SerialName("ERROR")
    data class Error(
        val message: String,
        val atFrameId: Int,
    ) : Outcome
}

/** One "step" on the timeline. */
@Serializable
data class Frame(
    val id: Int,
    val sourceFile: String,           // e.g. "PaymentService.kt"
    val line: Int,
    val methodSig: String,
    val locals: Map<String, JsonValue> = emptyMap(), // captured variable values at this frame
    val ioRef: Int? = null,           // -> IoEvent.id if this frame is an I/O boundary
    val branchRef: Int? = null,       // -> BranchHit.id if this frame is a decision
)

/** Method-call hierarchy node, for the call-stack panel. Click -> jump to [entryFrameId]. */
@Serializable
data class CallNode(
    val entryFrameId: Int,            // frame where this call begins
    val methodSig: String,
    val children: List<CallNode> = emptyList(),
)

@Serializable
data class BranchHit(
    val id: Int,
    val branchId: String,             // STABLE id, shared verbatim with the CFG node — see [BranchId]
    val sourceFile: String,
    val line: Int,
    val conditionText: String,        // "cardCountry.isInEEA"
    val taken: String,                // "TRUE" | "FALSE" | case label
    val drivenBy: Map<String, JsonValue> = emptyMap(), // values that decided it
)

@Serializable
data class IoEvent(
    val id: Int,
    val kind: IoKind,
    val label: String,                // "SELECT card by id" / "GET flag:RISKIFIED_HONOUR" / "POST riskified/decide"
    val request: JsonValue,           // query / key / request body
    val response: JsonValue,          // rows / value / response body (masked if needed)
)

@Serializable
enum class IoKind { DB, REDIS, HTTP }

/**
 * The single definition of the branch-identity scheme: `"{sourceFile}:{line}:{branchKind}:{ordinal}"`.
 *
 * Both the trace ([BranchHit.branchId]) and the CFG nodes are built through this function so the
 * two always join 1:1. `branchKind` is e.g. `"if"`, `"when"`, `"elvis"`; `ordinal` disambiguates
 * multiple branches sharing one line.
 */
object BranchId {
    fun of(sourceFile: String, line: Int, branchKind: String, ordinal: Int = 0): String =
        "$sourceFile:$line:$branchKind:$ordinal"
}
