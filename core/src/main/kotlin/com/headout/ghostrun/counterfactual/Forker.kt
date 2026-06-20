package com.headout.ghostrun.counterfactual

import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.trace.BranchHit
import com.headout.ghostrun.trace.JsonValue
import com.headout.ghostrun.trace.Trace
import kotlinx.serialization.json.JsonPrimitive

/**
 * Counterfactual timeline forker. Given an [override] of a captured value (or a direct branch
 * decision), it re-evaluates each recorded branch and reports what the request *would* have decided.
 *
 * Ground-truth honesty (the core principle): the forker NEVER fabricates a path. A branch is only
 * reported as CHANGED/UNCHANGED when its decision is determinable from the CFG + a known rule; when
 * the override touches inputs of a branch we have no rule for, it is marked [ForkStatus.UNKNOWN]
 * ("unknown beyond here") rather than guessed.
 */
class Forker(
    private val cfg: CfgBundle,
    private val trace: Trace,
    private val rules: PredicateRules,
) {
    fun fork(override: ForkOverride): ForkedPath {
        val base = mergedValues()
        val overridden = override.apply(base)
        val changedKeys = overridden.keys.filter { overridden[it] != base[it] }.toSet()

        val steps = trace.branches.sortedBy { it.id }.map { hit ->
            val directTarget = override is ForkOverride.BranchDecision && override.branchId == hit.branchId
            val affected = directTarget || (rules.inputKeys(hit.branchId) intersect changedKeys).isNotEmpty()

            if (!affected) {
                ForkStep(hit, forked = hit.taken, status = ForkStatus.UNCHANGED)
            } else {
                val forked = if (directTarget) (override as ForkOverride.BranchDecision).label
                else rules.evaluate(hit.branchId, overridden)
                when {
                    forked == null -> ForkStep(hit, forked = null, status = ForkStatus.UNKNOWN)
                    forked != hit.taken -> ForkStep(hit, forked = forked, status = ForkStatus.CHANGED)
                    else -> ForkStep(hit, forked = forked, status = ForkStatus.UNCHANGED)
                }
            }
        }

        val divergence = steps.firstOrNull { it.status == ForkStatus.CHANGED }
        return ForkedPath(
            override = override,
            steps = steps,
            divergenceBranchId = divergence?.branchId,
            summary = summarize(override, steps, divergence),
        )
    }

    /** Union of every branch's `drivenBy` — the value context the rules evaluate against. */
    private fun mergedValues(): Map<String, JsonValue> = buildMap {
        trace.branches.forEach { putAll(it.drivenBy) }
    }

    private fun summarize(override: ForkOverride, steps: List<ForkStep>, divergence: ForkStep?): String {
        val changed = steps.filter { it.status == ForkStatus.CHANGED }
        val unknown = steps.count { it.status == ForkStatus.UNKNOWN }
        return buildString {
            append(override.description)
            if (divergence == null) {
                append(" → no recorded decision changes")
            } else {
                append(" → diverges at ${divergence.hit.sourceFile}:${divergence.hit.line} (")
                append(changed.joinToString("; ") { "${it.hit.conditionText}: ${it.original} ⇒ ${it.forked}" })
                append(")")
            }
            if (unknown > 0) append(" • $unknown branch(es) undetermined (no rule for the overridden input)")
        }
    }
}

/** A counterfactual override. */
sealed interface ForkOverride {
    val description: String

    /** Apply this override to the value context, including any derived values. */
    fun apply(values: Map<String, JsonValue>): Map<String, JsonValue>

    data class CardCountry(val country: String) : ForkOverride {
        override val description get() = "cardCountry → $country"
        override fun apply(values: Map<String, JsonValue>) = values + mapOf(
            "cardCountry" to JsonPrimitive(country),
            "isPaymentIssuerInEEA" to JsonPrimitive(PredicateRules.isInEEA(country)),
        )
    }

    data class FeatureFlag(val flag: String, val enabled: Boolean) : ForkOverride {
        override val description get() = "$flag → $enabled"
        override fun apply(values: Map<String, JsonValue>) = values + (flag to JsonPrimitive(enabled))
    }

    data class Amount(val value: Double) : ForkOverride {
        override val description get() = "payableAmount → $value"
        override fun apply(values: Map<String, JsonValue>) = values + ("payableAmount" to JsonPrimitive(value))
    }

    /** Directly flip a branch's decision (the most general override). */
    data class BranchDecision(val branchId: String, val label: String) : ForkOverride {
        override val description get() = "$branchId → $label"
        override fun apply(values: Map<String, JsonValue>) = values
    }
}

enum class ForkStatus {
    /** The branch would decide differently. */
    CHANGED,

    /** The branch decides the same (or the override doesn't touch its inputs). */
    UNCHANGED,

    /** The override touches this branch's inputs but no rule can determine the outcome. */
    UNKNOWN,
}

data class ForkStep(
    val hit: BranchHit,
    val forked: String?,            // null when UNKNOWN
    val status: ForkStatus,
) {
    val branchId: String get() = hit.branchId
    val original: String get() = hit.taken
}

data class ForkedPath(
    val override: ForkOverride,
    val steps: List<ForkStep>,
    val divergenceBranchId: String?,
    val summary: String,
)

/**
 * Maps a branch to the captured-value keys it depends on, and (where known) recomputes its decision.
 * Implementations encode per-branch logic; a real capture agent could derive these, the demo provides
 * them by hand ([com.headout.ghostrun.seed] `DemoPredicateRules`).
 */
interface PredicateRules {
    fun inputKeys(branchId: String): Set<String>

    /** Recompute the branch's edge label from [values]; null means "not determinable" (stay honest). */
    fun evaluate(branchId: String, values: Map<String, JsonValue>): String?

    companion object {
        /** EEA membership for the issuer-country check (demo subset; UK is intentionally excluded). */
        val EEA_COUNTRIES = setOf(
            "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU", "IS", "IE",
            "IT", "LV", "LI", "LT", "LU", "MT", "NL", "NO", "PL", "PT", "RO", "SK", "SI", "ES", "SE",
        )

        fun isInEEA(country: String?): Boolean = country?.uppercase() in EEA_COUNTRIES
    }
}
