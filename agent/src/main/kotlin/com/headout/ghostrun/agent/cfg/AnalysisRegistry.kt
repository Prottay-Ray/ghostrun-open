package com.headout.ghostrun.agent.cfg

import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.cfg.CfgMethod
import com.headout.ghostrun.agent.cfg.MethodAnalyzer.MethodAnalysis
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide registry of [MethodAnalysis], keyed by [MethodAnalysis.methodKey].
 *
 * The block-probe transformer writes here during transform (one entry per instrumented method); the
 * [com.headout.ghostrun.agent.Recorder] reads here at flush time to (a) turn runtime block-coverage
 * into BranchHits and (b) recover the real sourceFile/firstLine for each frame. Because the probe
 * inserter and the CFG both come from the SAME [MethodAnalysis], block indices always agree.
 *
 * It also accumulates the analyzed [CfgMethod]s so the agent can persist ONE [CfgBundle] per
 * `repo@sha` (deduped by methodSig) — exactly the seeded-CFG shape the plugin/forker already consume.
 */
object AnalysisRegistry {

    private val byMethodKey = ConcurrentHashMap<String, MethodAnalysis>()
    private val suppressedMethodKeys = ConcurrentHashMap.newKeySet<String>()

    fun register(analysis: MethodAnalysis) {
        byMethodKey[analysis.methodKey] = analysis
    }

    fun suppress(methodKey: String) {
        suppressedMethodKeys.add(methodKey)
    }

    fun get(methodKey: String): MethodAnalysis? = byMethodKey[methodKey]

    fun isSuppressed(methodKey: String): Boolean = methodKey in suppressedMethodKeys

    /** Build a single CFG bundle from everything analyzed so far, deduped by methodSig. */
    fun buildBundle(repo: String, sha: String): CfgBundle {
        val byMethodSig = LinkedHashMap<String, CfgMethod>()
        for (a in byMethodKey.values) {
            byMethodSig.putIfAbsent(a.cfgMethod.methodSig, a.cfgMethod)
        }
        return CfgBundle(repo = repo, sourceCommitSha = sha, methods = byMethodSig.values.toList())
    }

    fun isEmpty(): Boolean = byMethodKey.isEmpty()

    /** Test/diagnostic reset. */
    fun reset() {
        byMethodKey.clear()
        suppressedMethodKeys.clear()
    }
}
