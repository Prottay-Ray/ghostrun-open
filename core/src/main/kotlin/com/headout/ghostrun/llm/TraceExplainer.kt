package com.headout.ghostrun.llm

import com.headout.ghostrun.trace.BranchHit
import com.headout.ghostrun.trace.JsonValue
import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.Trace
import kotlinx.serialization.json.JsonPrimitive

/**
 * Turns a [Trace] into grounded, plain-English insight. The trace is the ground truth: every prompt
 * injects the recorded facts (branch decisions + their drivenBy values, I/O, outcome) and instructs
 * the model to explain ONLY from those facts and never to infer the execution path. When the LLM is
 * unavailable (no key / network blip), it falls back to a deterministic factual summary built from the
 * trace itself — so the insight beat never hangs and never fabricates.
 */
class TraceExplainer(
    private val llm: LlmClient?,
    private val cache: NarrationCache = NarrationCache(),
) {
    fun narrate(trace: Trace): String = explain(
        cacheKey(trace, "narrate"),
        prompt = """
            $GROUNDING
            Task: Explain, step by step in plain English, what this request did and why each decision
            went the way it did. Reference the real values. Keep it tight (a short paragraph or a few bullets).

            ${digest(trace)}
        """.trimIndent(),
        fallback = { factualSummary(trace) },
    )

    fun rootCause(trace: Trace): String = explain(
        cacheKey(trace, "rootcause"),
        prompt = """
            $GROUNDING
            Task: This request's outcome is ${outcomeText(trace)}. Identify the most likely root cause,
            naming the specific failing I/O boundary or branch decision from the facts. If the outcome is
            SUCCESS, say so and name the decisive approving factors. Do not speculate beyond the facts.

            ${digest(trace)}
        """.trimIndent(),
        fallback = { factualSummary(trace) },
    )

    fun answer(trace: Trace, question: String): String = explain(
        cacheKey(trace, "qa:$question"),
        prompt = """
            $GROUNDING
            Question from the engineer: "$question"
            Answer using only the facts below. If the facts don't contain the answer, say it isn't captured.

            ${digest(trace)}
        """.trimIndent(),
        fallback = { "LLM unavailable. Facts for this request:\n\n${factualSummary(trace)}" },
    )

    fun proposeFix(trace: Trace, branch: BranchHit): String = explain(
        cacheKey(trace, "fix:${branch.branchId}"),
        prompt = """
            $GROUNDING
            Task: Propose a concrete code guard at ${branch.sourceFile}:${branch.line} that would change the
            decision "${branch.conditionText}" (which took ${branch.taken}). Give a one-line rationale and a
            small code sketch. Only reference values present in the facts.

            ${digest(trace)}
        """.trimIndent(),
        fallback = {
            "LLM unavailable. The decision at ${branch.sourceFile}:${branch.line} " +
                "(${branch.conditionText}) took ${branch.taken}, driven by ${renderMap(branch.drivenBy)}."
        },
    )

    // ---- internals ----------------------------------------------------------

    private fun explain(key: String, prompt: String, fallback: () -> String): String {
        cache.get(key)?.let { return it }
        val client = llm ?: return fallback()
        return runCatching { client.complete(prompt) }
            .map { it.also { result -> cache.put(key, result) } } // cache successes only
            .getOrElse { fallback() }
    }

    private fun cacheKey(trace: Trace, kind: String) =
        "${trace.requestId}|${llm?.name ?: "facts"}|$kind"

    /** The grounding contract injected into every prompt. */
    private val GROUNDING = """
        You are GhostRun, explaining a RECORDED production request to an engineer. The facts below are
        ground truth captured at runtime. Rules:
        - Explain only from the provided facts. Never invent branches, values, I/O, or methods.
        - Do not infer or reconstruct the execution path — it is given. Use it; don't guess it.
        - If something isn't in the facts, say "not captured" rather than speculating.
    """.trimIndent()

    /** Compact, readable fact digest fed to the model. */
    private fun digest(trace: Trace): String = buildString {
        appendLine("REQUEST ${trace.requestId}  (repo ${trace.repo} @ ${trace.sourceCommitSha.take(8)})")
        appendLine("OUTCOME: ${outcomeText(trace)}")
        appendLine()
        appendLine("BRANCH DECISIONS (in execution order):")
        trace.branches.sortedBy { it.id }.forEach { b ->
            appendLine("- ${b.sourceFile}:${b.line}  ${b.conditionText}  =>  ${b.taken}   [driven by: ${renderMap(b.drivenBy)}]")
        }
        appendLine()
        appendLine("I/O BOUNDARIES:")
        trace.io.forEach { io -> appendLine("- [${io.kind}] ${io.label}  =>  ${renderValue(io.response)}") }
        appendLine()
        appendLine("FRAMES: ${trace.frames.size} steps, from ${trace.frames.firstOrNull()?.methodSig ?: "?"}")
    }

    /** Deterministic, fact-only summary — the offline/grounded fallback. */
    private fun factualSummary(trace: Trace): String = buildString {
        appendLine("Request ${trace.requestId} ended ${outcomeText(trace)}.")
        val changed = trace.branches.sortedBy { it.id }
        appendLine("It made ${changed.size} branch decisions:")
        changed.forEach { b -> appendLine("  • ${b.conditionText} → ${b.taken} (${renderMap(b.drivenBy)})") }
        (trace.outcome as? Outcome.Error)?.let {
            appendLine("Failure: \"${it.message}\" at frame ${it.atFrameId}.")
        }
    }.trim()

    private fun outcomeText(trace: Trace): String = when (val o = trace.outcome) {
        is Outcome.Success -> "SUCCESS"
        is Outcome.Error -> "ERROR(\"${o.message}\" at frame ${o.atFrameId})"
    }

    private fun renderMap(map: Map<String, JsonValue>): String =
        map.entries.joinToString(", ") { (k, v) -> "$k=${renderValue(v)}" }

    private fun renderValue(value: JsonValue): String =
        if (value is JsonPrimitive) value.content else value.toString()
}
