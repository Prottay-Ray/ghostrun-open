package com.headout.ghostrun.agent.cfg

import com.headout.ghostrun.cfg.CfgEdge
import com.headout.ghostrun.cfg.CfgMethod
import com.headout.ghostrun.cfg.CfgNode
import com.headout.ghostrun.trace.BranchId
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode

/**
 * Generic CFG-from-bytecode analyzer (ASM tree API).
 *
 * The SAME [MethodAnalysis] produced here drives BOTH the persisted [CfgMethod] and the runtime
 * block-probe numbering, so the static graph and the runtime coverage can never drift: a block's
 * index is its position in [MethodAnalysis.leaderIndexToBlock] and the probe inserter inserts
 * `Recorder.block(methodKey, blockIndex)` at exactly that leader.
 *
 * ## Basic-block computation (deterministic)
 * A *leader* (first instruction of a block) is:
 *  - the method's first real instruction,
 *  - any jump / switch target label,
 *  - the instruction immediately following any jump / switch / return / throw,
 *  - an exception-handler start label.
 *
 * Blocks are numbered `0..n` in ascending order of their leader's instruction index — stable and
 * reproducible across runs given the same bytecode.
 *
 * ## Branch nodes & edge labels
 * For a block whose last real instruction is a conditional jump (`IF*`) we emit a branch [CfgNode]:
 *  - `branchId = BranchId.of(sourceFile, line, "if", ordinal)`
 *  - the **jump-taken** successor is labelled `"TRUE"`, the **fallthrough** successor `"FALSE"`.
 *
 *    NOTE: TRUE/FALSE here are a *bytecode jump-vs-fallthrough convention*, NOT the source-level truth
 *    of the original expression. The Kotlin/Java compiler frequently inverts a condition (e.g. `if (x)`
 *    compiles to `IFEQ skip`, so the jump is taken when the source condition is FALSE). We label the
 *    jump edge TRUE consistently; the plugin/forker only need a stable 1:1 join, not source semantics.
 *
 * For a switch (`TABLESWITCH`/`LOOKUPSWITCH`) we emit `branchKind="switch"`; each case key becomes an
 * edge label (the integer key as a string) and the default target is labelled `"default"`.
 *
 * Non-branch blocks become linear nodes with a single `""`-labelled edge to the next block; terminal
 * blocks (ending in return/throw) have no outgoing edges.
 *
 * Robust by contract: [analyze] never throws — on any failure it returns null and the caller skips
 * the method (both CFG emission and probing).
 */
object MethodAnalyzer {

    private val CONDITIONAL_JUMPS = setOf(
        Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
        Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
        Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE,
        Opcodes.IFNULL, Opcodes.IFNONNULL,
    )

    /**
     * For each block that is a *successor of a branch*, this tells which branch + which edge entering
     * that block represents. Runtime block-coverage is converted to BranchHits with this: if the
     * branch-block executed AND this successor block executed, emit `BranchHit(branchId, taken=edgeLabel)`.
     */
    data class BranchEdgeRef(
        val branchId: String,
        val sourceFile: String,
        val line: Int,
        val conditionText: String,
        val edgeLabel: String,
    )

    /**
     * Result of analyzing one method. [cfgMethod] is persisted; [branchRefsByBlock] + [methodKey] drive
     * runtime BranchHit synthesis; [firstLine]/[sourceFile] fix up [Frame] coordinates.
     */
    data class MethodAnalysis(
        val methodKey: String,
        val cfgMethod: CfgMethod,
        val sourceFile: String,
        val firstLine: Int,
        /** blockIndex -> the branch-edges that entering this block represents (>=1 if it's a branch target). */
        val branchRefsByBlock: Map<Int, List<BranchEdgeRef>>,
        /** blockIndex -> the branchId of a branch whose decision lives in THIS block (for branchRef wiring). */
        val branchBlockIds: Map<Int, String>,
        /** blockIndex -> source line where that block begins. Used for runtime path-entry frames. */
        val blockStartLines: Map<Int, Int>,
        /** blockIndex values whose block exits the method through a return opcode. */
        val returnBlocks: Set<Int>,
        /** Number of basic blocks; probe insertion emits indices [0, blockCount). */
        val blockCount: Int,
        /** Method argument names from the debug local-variable table, when present. */
        val paramNames: List<String>? = null,
    )

    /** Stable runtime key shared by the probe inserter and the Recorder registry. */
    fun methodKey(binaryClassName: String, methodName: String, descriptor: String): String =
        "$binaryClassName#$methodName$descriptor"

    fun analyze(classNode: ClassNode, method: MethodNode): MethodAnalysis? {
        return try {
            analyzeInternal(classNode, method)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Ordered `(blockIndex -> leader instruction)` for the probe inserter. Computed by the SAME
     * routine that [analyze] uses, guaranteeing block-index agreement. Returns null on any failure.
     */
    fun leaderInstructions(method: MethodNode): List<Pair<Int, AbstractInsnNode>>? {
        return try {
            val insnList = method.instructions.toArray().toList()
            if (insnList.isEmpty()) return null
            val indexOf = HashMap<AbstractInsnNode, Int>(insnList.size)
            insnList.forEachIndexed { i, insn -> indexOf[insn] = i }
            val leaders = computeLeaderIndices(insnList, indexOf, method)
            leaders.mapIndexed { blockIndex, insnIdx -> blockIndex to insnList[insnIdx] }
        } catch (t: Throwable) {
            null
        }
    }

    /** Sorted ascending leader instruction indices (deterministic block boundaries). */
    private fun computeLeaderIndices(
        insnList: List<AbstractInsnNode>,
        indexOf: Map<AbstractInsnNode, Int>,
        method: MethodNode,
    ): List<Int> {
        val leaderIdx = sortedSetOf<Int>()

        // first REAL instruction is a leader
        firstRealIndex(insnList)?.let { leaderIdx.add(it) }

        for ((i, insn) in insnList.withIndex()) {
            when (insn) {
                is JumpInsnNode -> {
                    indexOf[insn.label]?.let { leaderIdx.add(it) }
                    nextRealIndex(insnList, i)?.let { leaderIdx.add(it) }
                }
                is TableSwitchInsnNode -> {
                    indexOf[insn.dflt]?.let { leaderIdx.add(it) }
                    insn.labels.forEach { l -> indexOf[l]?.let { leaderIdx.add(it) } }
                    nextRealIndex(insnList, i)?.let { leaderIdx.add(it) }
                }
                is LookupSwitchInsnNode -> {
                    indexOf[insn.dflt]?.let { leaderIdx.add(it) }
                    insn.labels.forEach { l -> indexOf[l]?.let { leaderIdx.add(it) } }
                    nextRealIndex(insnList, i)?.let { leaderIdx.add(it) }
                }
                else -> if (isReturnOrThrow(insn.opcode)) {
                    nextRealIndex(insnList, i)?.let { leaderIdx.add(it) }
                }
            }
        }

        // exception-handler starts are leaders
        method.tryCatchBlocks?.forEach { tc ->
            indexOf[tc.handler]?.let { leaderIdx.add(it) }
        }

        return leaderIdx.toList()
    }

    private fun analyzeInternal(classNode: ClassNode, method: MethodNode): MethodAnalysis? {
        val instructions = method.instructions
        if (instructions.size() == 0) return null

        val binaryClassName = classNode.name.replace('/', '.')
        val sourceFile = classNode.sourceFile?.takeIf { it.isNotBlank() }
            ?: (simpleName(binaryClassName) + ".kt")
        val methodKey = methodKey(classNode.name, method.name, method.desc)
        val methodSig = "$binaryClassName.${method.name}${method.desc}"

        // Index every instruction so we can number blocks deterministically.
        val insnList = instructions.toArray().toList()
        val indexOf = HashMap<AbstractInsnNode, Int>(insnList.size)
        insnList.forEachIndexed { i, insn -> indexOf[insn] = i }

        // ---- 1) Compute leaders (shared with the probe inserter so block indices match exactly) ----
        val leaders = computeLeaderIndices(insnList, indexOf, method)
        if (leaders.isEmpty()) return null

        // ---- 2) Number blocks 0..n in ascending leader order --------------------------------------
        val blockCount = leaders.size

        // map every instruction index -> its owning block (the greatest leader <= idx)
        fun blockOfInsnIdx(idx: Int): Int {
            var lo = 0
            var hi = leaders.size - 1
            var ans = 0
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                if (leaders[mid] <= idx) {
                    ans = mid; lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return ans
        }

        // last real instruction of each block + its line
        data class BlockInfo(
            val index: Int,
            val leaderInsnIdx: Int,
            val lastReal: AbstractInsnNode?,
            val line: Int,
        )

        val blocks = leaders.mapIndexed { b, leaderInsnIdxValue ->
            val nextLeaderIdx = leaders.getOrNull(b + 1) ?: insnList.size
            var lastReal: AbstractInsnNode? = null
            var i = leaderInsnIdxValue
            while (i < nextLeaderIdx) {
                val insn = insnList[i]
                if (insn.opcode >= 0) lastReal = insn
                i++
            }
            BlockInfo(b, leaderInsnIdxValue, lastReal, lineAt(insnList, leaderInsnIdxValue))
        }

        // ---- 3) Build edges + branch nodes --------------------------------------------------------
        val branchRefsByBlock = HashMap<Int, MutableList<BranchEdgeRef>>()
        val branchBlockIds = HashMap<Int, String>()
        val returnBlocks = LinkedHashSet<Int>()
        // line -> running ordinal so multiple branches on one line get 0,1,2...
        val ordinalByLine = HashMap<Int, Int>()

        val nodes = ArrayList<CfgNode>(blockCount)

        for (block in blocks) {
            val nodeId = "B${block.index}"
            val last = block.lastReal
            val lastIdx = last?.let { indexOf[it] } ?: -1
            val opcode = last?.opcode ?: -1
            val branchLine = if (last != null) lineAt(insnList, lastIdx) else block.line

            when {
                last is JumpInsnNode && opcode in CONDITIONAL_JUMPS -> {
                    val ordinal = ordinalByLine.getOrDefault(branchLine, 0)
                    ordinalByLine[branchLine] = ordinal + 1
                    val branchId = BranchId.of(sourceFile, branchLine, "if", ordinal)
                    val conditionText = conditionText(opcode, binaryClassName, sourceFile, branchLine)

                    val takenBlock = blockOfInsnIdx(indexOf[last.label] ?: lastIdx)
                    val fallthroughInsnIdx = nextRealIndex(insnList, lastIdx)
                    val falseBlock = fallthroughInsnIdx?.let { blockOfInsnIdx(it) }

                    val edges = ArrayList<CfgEdge>(2)
                    edges.add(CfgEdge(to = "B$takenBlock", label = "TRUE"))
                    addBranchRef(branchRefsByBlock, takenBlock, BranchEdgeRef(branchId, sourceFile, branchLine, conditionText, "TRUE"))
                    if (falseBlock != null) {
                        edges.add(CfgEdge(to = "B$falseBlock", label = "FALSE"))
                        addBranchRef(branchRefsByBlock, falseBlock, BranchEdgeRef(branchId, sourceFile, branchLine, conditionText, "FALSE"))
                    }

                    branchBlockIds[block.index] = branchId
                    nodes.add(
                        CfgNode(
                            id = nodeId,
                            label = conditionText,
                            sourceFile = sourceFile,
                            startLine = branchLine,
                            endLine = branchLine,
                            branchId = branchId,
                            conditionText = conditionText,
                            outgoing = edges,
                        ),
                    )
                }

                last is TableSwitchInsnNode || last is LookupSwitchInsnNode -> {
                    val ordinal = ordinalByLine.getOrDefault(branchLine, 0)
                    ordinalByLine[branchLine] = ordinal + 1
                    val branchId = BranchId.of(sourceFile, branchLine, "switch", ordinal)
                    val conditionText = "SWITCH @${simpleName(binaryClassName)}.$sourceFile:$branchLine"

                    val edges = ArrayList<CfgEdge>()
                    val keysAndLabels: List<Pair<String, LabelNode>> = when (last) {
                        is TableSwitchInsnNode ->
                            (last.min..last.max).mapIndexed { i, k -> k.toString() to last.labels[i] }
                        is LookupSwitchInsnNode ->
                            last.keys.mapIndexed { i, k -> k.toString() to last.labels[i] }
                        else -> emptyList()
                    }
                    for ((key, lbl) in keysAndLabels) {
                        val tgt = blockOfInsnIdx(indexOf[lbl] ?: lastIdx)
                        edges.add(CfgEdge(to = "B$tgt", label = key))
                        addBranchRef(branchRefsByBlock, tgt, BranchEdgeRef(branchId, sourceFile, branchLine, conditionText, key))
                    }
                    val dfltLabel = when (last) {
                        is TableSwitchInsnNode -> last.dflt
                        is LookupSwitchInsnNode -> last.dflt
                        else -> null
                    }
                    if (dfltLabel != null) {
                        val tgt = blockOfInsnIdx(indexOf[dfltLabel] ?: lastIdx)
                        edges.add(CfgEdge(to = "B$tgt", label = "default"))
                        addBranchRef(branchRefsByBlock, tgt, BranchEdgeRef(branchId, sourceFile, branchLine, conditionText, "default"))
                    }

                    branchBlockIds[block.index] = branchId
                    nodes.add(
                        CfgNode(
                            id = nodeId,
                            label = conditionText,
                            sourceFile = sourceFile,
                            startLine = branchLine,
                            endLine = branchLine,
                            branchId = branchId,
                            conditionText = conditionText,
                            outgoing = edges,
                        ),
                    )
                }

                last != null && last is JumpInsnNode && opcode == Opcodes.GOTO -> {
                    // unconditional jump -> single linear edge to its target block
                    val tgt = blockOfInsnIdx(indexOf[last.label] ?: lastIdx)
                    nodes.add(linearNode(nodeId, sourceFile, block.line, listOf(CfgEdge(to = "B$tgt", label = ""))))
                }

                last != null && isReturnOrThrow(opcode) -> {
                    // terminal: no outgoing
                    if (isMethodReturn(opcode)) returnBlocks.add(block.index)
                    nodes.add(linearNode(nodeId, sourceFile, block.line, emptyList()))
                }

                else -> {
                    // plain linear block -> fallthrough to the next block (if any)
                    val nextBlock = if (block.index + 1 < blockCount) "B${block.index + 1}" else null
                    val edges = if (nextBlock != null) listOf(CfgEdge(to = nextBlock, label = "")) else emptyList()
                    nodes.add(linearNode(nodeId, sourceFile, block.line, edges))
                }
            }
        }

        val firstLine = blocks.firstOrNull()?.line?.takeIf { it > 0 }
            ?: insnList.firstNotNullOfOrNull { (it as? LineNumberNode)?.line } ?: 0

        val cfgMethod = CfgMethod(
            methodSig = methodSig,
            sourceFile = sourceFile,
            entryNodeId = "B0",
            nodes = nodes,
        )

        return MethodAnalysis(
            methodKey = methodKey,
            cfgMethod = cfgMethod,
            sourceFile = sourceFile,
            firstLine = firstLine,
            branchRefsByBlock = branchRefsByBlock,
            branchBlockIds = branchBlockIds,
            blockStartLines = blocks.associate { it.index to it.line },
            returnBlocks = returnBlocks,
            blockCount = blockCount,
            paramNames = parameterNames(method),
        )
    }

    private fun parameterNames(method: MethodNode): List<String>? {
        val locals = method.localVariables ?: return null
        val argTypes = Type.getArgumentTypes(method.desc)
        if (argTypes.isEmpty()) return emptyList()

        val names = ArrayList<String?>(argTypes.size)
        var slot = if ((method.access and Opcodes.ACC_STATIC) != 0) 0 else 1
        for (arg in argTypes) {
            val name = locals
                .asSequence()
                .filter { it.index == slot }
                .map { it.name }
                .firstOrNull { isUsefulLocalName(it) }
            names.add(name)
            slot += arg.size
        }

        return if (names.any { it != null }) names.mapIndexed { i, name -> name ?: "value${i + 1}" } else null
    }

    private fun isUsefulLocalName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        if (name == "this") return false
        if (name.startsWith("$")) return false
        if (name.matches(Regex("arg\\d+"))) return false
        return true
    }

    private fun linearNode(id: String, sourceFile: String, line: Int, edges: List<CfgEdge>) =
        CfgNode(
            id = id,
            label = if (edges.isEmpty()) "exit" else "block",
            sourceFile = sourceFile,
            startLine = line,
            endLine = line,
            branchId = null,
            conditionText = null,
            outgoing = edges,
        )

    private fun addBranchRef(
        map: HashMap<Int, MutableList<BranchEdgeRef>>,
        block: Int,
        ref: BranchEdgeRef,
    ) {
        map.getOrPut(block) { ArrayList() }.add(ref)
    }

    /** A readable token — bytecode can't recover the source expression, this is the documented stand-in. */
    private fun conditionText(opcode: Int, binaryClassName: String, sourceFile: String, line: Int): String =
        "${opcodeName(opcode)} @${simpleName(binaryClassName)}.$sourceFile:$line"

    private fun isReturnOrThrow(opcode: Int): Boolean = opcode in INT_RETURNS || opcode == Opcodes.ATHROW

    private fun isMethodReturn(opcode: Int): Boolean = opcode in INT_RETURNS

    private val INT_RETURNS = setOf(
        Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN, Opcodes.RETURN,
    )

    private fun firstRealIndex(insnList: List<AbstractInsnNode>): Int? {
        for (i in insnList.indices) if (insnList[i].opcode >= 0) return i
        // no real opcode (all labels/lines) — fall back to index 0 so we still have a leader
        return if (insnList.isNotEmpty()) 0 else null
    }

    private fun nextRealIndex(insnList: List<AbstractInsnNode>, from: Int): Int? {
        var i = from + 1
        while (i < insnList.size) {
            if (insnList[i].opcode >= 0) return i
            i++
        }
        return null
    }

    /** Nearest preceding LineNumberNode at-or-before [idx]; 0 if none. */
    private fun lineAt(insnList: List<AbstractInsnNode>, idx: Int): Int {
        if (idx < 0) return 0
        var i = idx
        while (i >= 0) {
            val n = insnList.getOrNull(i)
            if (n is LineNumberNode) return n.line
            i--
        }
        // none before -> take the first line in the method (debug info often starts after the leader label)
        return insnList.firstNotNullOfOrNull { (it as? LineNumberNode)?.line } ?: 0
    }

    private fun simpleName(binaryClassName: String): String {
        val afterDot = binaryClassName.substringAfterLast('.')
        return afterDot.substringBefore('$').ifEmpty { afterDot }
    }

    private fun opcodeName(opcode: Int): String = when (opcode) {
        Opcodes.IFEQ -> "IFEQ"; Opcodes.IFNE -> "IFNE"; Opcodes.IFLT -> "IFLT"
        Opcodes.IFGE -> "IFGE"; Opcodes.IFGT -> "IFGT"; Opcodes.IFLE -> "IFLE"
        Opcodes.IF_ICMPEQ -> "IF_ICMPEQ"; Opcodes.IF_ICMPNE -> "IF_ICMPNE"
        Opcodes.IF_ICMPLT -> "IF_ICMPLT"; Opcodes.IF_ICMPGE -> "IF_ICMPGE"
        Opcodes.IF_ICMPGT -> "IF_ICMPGT"; Opcodes.IF_ICMPLE -> "IF_ICMPLE"
        Opcodes.IF_ACMPEQ -> "IF_ACMPEQ"; Opcodes.IF_ACMPNE -> "IF_ACMPNE"
        Opcodes.IFNULL -> "IFNULL"; Opcodes.IFNONNULL -> "IFNONNULL"
        else -> "IF"
    }
}
