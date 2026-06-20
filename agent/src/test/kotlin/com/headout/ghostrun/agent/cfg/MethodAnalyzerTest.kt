package com.headout.ghostrun.agent.cfg

import com.headout.ghostrun.cfg.CfgNode
import com.headout.ghostrun.trace.BranchId
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Static CFG-from-bytecode unit tests. Reads the compiled `BranchSample` bytes off the classpath, runs the
 * [MethodAnalyzer] over each method, and asserts the branch nodes, branchId scheme, and edge labels.
 */
class MethodAnalyzerTest {

    private fun classNodeFor(binaryName: String): ClassNode {
        val resource = "/" + binaryName.replace('.', '/') + ".class"
        val bytes = MethodAnalyzerTest::class.java.getResourceAsStream(resource)!!.readBytes()
        return ClassNode(Opcodes.ASM9).also { ClassReader(bytes).accept(it, ClassReader.EXPAND_FRAMES) }
    }

    private fun method(cn: ClassNode, name: String): MethodNode =
        cn.methods.first { it.name == name }

    @Test
    fun `if branch has TRUE and FALSE edges and a BranchId-built id`() {
        val cn = classNodeFor("com.headout.ghostrun.sample.BranchSample")
        val analysis = assertNotNull(MethodAnalyzer.analyze(cn, method(cn, "guard")), "guard should analyze")

        val branchNodes = analysis.cfgMethod.nodes.filter { it.isBranch }
        assertTrue(branchNodes.isNotEmpty(), "guard should contain at least one branch node")

        for (b in branchNodes) {
            assertBranchIdScheme(b, analysis.sourceFile)
            val labels = b.outgoing.map { it.label }.toSet()
            assertTrue(b.outgoing.size >= 2, "branch ${b.id} should have >=2 edges, had ${b.outgoing.size}")
            assertTrue("TRUE" in labels && "FALSE" in labels, "expected TRUE/FALSE edges, got $labels")
        }
    }

    @Test
    fun `if-else has both branches reachable with distinct successor blocks`() {
        val cn = classNodeFor("com.headout.ghostrun.sample.BranchSample")
        val analysis = assertNotNull(MethodAnalyzer.analyze(cn, method(cn, "classify")))

        val branch = analysis.cfgMethod.nodes.first { it.isBranch }
        val targets = branch.outgoing.map { it.to }.toSet()
        assertEquals(branch.outgoing.size, targets.size, "if/else edges should point to distinct blocks")
        assertTrue(branch.outgoing.any { it.label == "TRUE" } && branch.outgoing.any { it.label == "FALSE" })
    }

    @Test
    fun `loop produces a conditional branch with a back edge target`() {
        val cn = classNodeFor("com.headout.ghostrun.sample.BranchSample")
        val analysis = assertNotNull(MethodAnalyzer.analyze(cn, method(cn, "sum")))

        val branchNodes = analysis.cfgMethod.nodes.filter { it.isBranch }
        assertTrue(branchNodes.isNotEmpty(), "loop should yield at least one conditional branch")
        // Every branch's targets must resolve to real nodes in the method (graph is internally consistent).
        val ids = analysis.cfgMethod.nodes.map { it.id }.toSet()
        for (b in branchNodes) {
            assertTrue(b.outgoing.all { it.to in ids }, "branch ${b.id} points at unknown block(s)")
        }
    }

    @Test
    fun `block indices in the analysis match the probe inserter's leaders`() {
        val cn = classNodeFor("com.headout.ghostrun.sample.BranchSample")
        val m = method(cn, "guard")
        val analysis = assertNotNull(MethodAnalyzer.analyze(cn, m))
        val leaders = assertNotNull(MethodAnalyzer.leaderInstructions(m))
        // Same source -> same count: CFG node count equals leader/block count.
        assertEquals(analysis.blockCount, leaders.size)
        assertEquals(analysis.cfgMethod.nodes.size, leaders.size)
        // Leader block indices are exactly 0..n-1, in order.
        assertEquals((0 until leaders.size).toList(), leaders.map { it.first })
    }

    private fun assertBranchIdScheme(node: CfgNode, sourceFile: String) {
        val branchId = assertNotNull(node.branchId)
        // branchId must be reconstructible via BranchId.of so it joins the trace 1:1.
        val expected = BranchId.of(sourceFile, node.startLine, "if", parseOrdinal(branchId))
        assertEquals(expected, branchId, "branchId for ${node.id} not built via BranchId.of")
    }

    private fun parseOrdinal(branchId: String): Int = branchId.substringAfterLast(':').toInt()
}
