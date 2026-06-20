package com.headout.ghostrun.cfg

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/**
 * Static control-flow graph for the demo methods. The CFG carries *completeness* — every branch and
 * BOTH its outgoing edges — while the runtime trace only *colors* the taken edge. That split is what
 * makes counterfactual forking (Phase 3) cheap: it's a re-walk of this graph with one predicate flipped.
 *
 * Branch identity: every branching [CfgNode.branchId] is built through
 * [com.headout.ghostrun.trace.BranchId] so it joins 1:1 to a trace `BranchHit.branchId`.
 *
 * For the hackathon demo these are hand-authored (Phase 1). The generic counterpart — deriving CFGs
 * from bytecode + line tables — is the stretch agent (Phase 5); it emits the same id scheme.
 */
@Serializable
data class CfgBundle(
    val repo: String,
    val sourceCommitSha: String,     // must match the trace it's rendered against
    val methods: List<CfgMethod>,
) {
    /** All branch nodes across all methods, in declaration order. */
    val branchNodes: List<CfgNode> get() = methods.flatMap { it.nodes }.filter { it.isBranch }

    fun nodeByBranchId(branchId: String): CfgNode? =
        methods.asSequence().flatMap { it.nodes.asSequence() }.firstOrNull { it.branchId == branchId }

    fun nodeById(id: String): CfgNode? =
        methods.asSequence().flatMap { it.nodes.asSequence() }.firstOrNull { it.id == id }

    /**
     * Keep only branch nodes relevant to one request plus their immediate outgoing target nodes.
     * This is the compact shape embedded into a trace document so replay does not need a separate CFG
     * collection or a full repo/method graph per request.
     */
    fun sliceFor(branchIds: Set<String>): CfgBundle {
        if (branchIds.isEmpty()) return copy(methods = emptyList())
        val sliced = methods.mapNotNull { method ->
            val byId = method.nodes.associateBy { it.id }
            val keep = LinkedHashSet<String>()
            method.nodes
                .filter { it.branchId in branchIds }
                .forEach { node ->
                    keep.add(node.id)
                    node.outgoing.forEach { keep.add(it.to) }
                }
            if (keep.isEmpty()) return@mapNotNull null
            val nodes = method.nodes.filter { it.id in keep }
            method.copy(entryNodeId = nodes.firstOrNull()?.id ?: method.entryNodeId, nodes = nodes)
        }
        return copy(methods = sliced)
    }
}

@Serializable
data class CfgMethod(
    val methodSig: String,
    val sourceFile: String,
    val entryNodeId: String,
    val nodes: List<CfgNode>,
)

/**
 * A CFG node. A *linear* node has [branchId] == null and a single outgoing edge (or none, if it's a
 * terminal). A *branch* node carries a stable [branchId] + [conditionText] and >= 2 outgoing edges,
 * one per possible decision (the trace's `BranchHit.taken` matches exactly one [CfgEdge.label]).
 */
@Serializable
data class CfgNode(
    val id: String,
    val label: String,               // human-readable, e.g. "isInEEA?" or "create charge"
    val sourceFile: String,
    val startLine: Int,
    val endLine: Int,
    val branchId: String? = null,    // set iff this node is a decision (joins to BranchHit.branchId)
    val conditionText: String? = null,
    val outgoing: List<CfgEdge> = emptyList(),
) {
    val isBranch: Boolean get() = branchId != null
}

/** A directed edge. [label] is the decision value: "TRUE" | "FALSE" | a `when` case | "" for linear flow. */
@Serializable
data class CfgEdge(
    val to: String,
    val label: String = "",
)

object CfgJson {
    val compact: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    val pretty: Json = Json(from = compact) { prettyPrint = true }

    fun encode(bundle: CfgBundle): String = compact.encodeToString(CfgBundle.serializer(), bundle)
    fun decode(text: String): CfgBundle = compact.decodeFromString(CfgBundle.serializer(), text)
}

/** File-based CFG cache (offline fallback, mirrors [com.headout.ghostrun.trace.TraceJsonFile]). */
object CfgJsonFile {
    fun export(bundle: CfgBundle, path: Path) {
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(path, CfgJson.pretty.encodeToString(CfgBundle.serializer(), bundle))
    }

    fun import(path: Path): CfgBundle = CfgJson.decode(Files.readString(path))
}
