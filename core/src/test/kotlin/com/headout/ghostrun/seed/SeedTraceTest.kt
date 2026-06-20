package com.headout.ghostrun.seed

import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.TraceJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SeedTraceTest {

    private val trace = SeedCheckoutTrace.success()
    private val error = SeedCheckoutTrace.error()
    private val cfg = DemoCfg.bundle()

    @Test
    fun `success trace is bounded to a dramatic slice (15-25 frames)`() {
        assertTrue(trace.frames.size in 15..25, "expected 15-25 frames, got ${trace.frames.size}")
        assertEquals(Outcome.Success, trace.outcome)
        assertTrue(trace.repo.isNotBlank() && trace.sourceCommitSha.isNotBlank())
    }

    @Test
    fun `success trace round-trips through JSON`() {
        assertEquals(trace, TraceJson.decode(TraceJson.encode(trace)))
    }

    @Test
    fun `seeded trace can carry its request-local CFG slice`() {
        val withCfg = trace.copy(cfg = cfg.sliceFor(trace.branches.mapTo(LinkedHashSet()) { it.branchId }))
        assertNotNull(withCfg.cfg)
        trace.branches.forEach { hit ->
            assertNotNull(withCfg.cfg!!.nodeByBranchId(hit.branchId))
        }
        assertEquals(withCfg, TraceJson.decode(TraceJson.encode(withCfg)))
    }

    @Test
    fun `trace covers the headline demo branch points`() {
        val lines = trace.branches.map { it.line }.toSet()
        // EEA (790), 3DS (793), fraud BLOCK (669), session-vs-direct (434) — the criteria branch lines.
        listOf(790, 793, 669, 434).forEach { line ->
            assertTrue(line in lines, "demo trace must include a branch at PaymentService.kt:$line")
        }
    }

    @Test
    fun `every BranchHit branchId joins 1 to 1 to a CFG node`() {
        trace.branches.forEach { hit ->
            val node = cfg.nodeByBranchId(hit.branchId)
            assertNotNull(node, "no CFG node for branchId=${hit.branchId} (${hit.conditionText})")
            assertTrue(node.isBranch, "CFG node for ${hit.branchId} must be a branch node")
        }
    }

    @Test
    fun `branchIds are unique within the trace and within the CFG`() {
        val traceIds = trace.branches.map { it.branchId }
        assertEquals(traceIds.size, traceIds.toSet().size, "trace branchIds must be unique")
        val cfgIds = cfg.branchNodes.map { it.branchId }
        assertEquals(cfgIds.size, cfgIds.toSet().size, "CFG branch node ids must be unique")
    }

    @Test
    fun `each taken decision matches one of the CFG node's edge labels (untaken edges present)`() {
        trace.branches.forEach { hit ->
            val node = cfg.nodeByBranchId(hit.branchId)!!
            val labels = node.outgoing.map { it.label }
            assertTrue(
                hit.taken in labels,
                "taken='${hit.taken}' for ${hit.branchId} not among CFG edges $labels",
            )
            assertTrue(node.outgoing.size >= 2, "branch ${hit.branchId} must keep its untaken edge(s) in the CFG")
        }
    }

    @Test
    fun `CFG covers the known branch lines`() {
        val cfgBranchLines = cfg.branchNodes.map { it.startLine }.toSet()
        listOf(790, 793, 669, 434, 1038, 738, 761, 733, 704).forEach { line ->
            assertTrue(line in cfgBranchLines, "CFG must cover branch line $line")
        }
    }

    @Test
    fun `frame ioRef and branchRef point at real events`() {
        val ioIds = trace.io.map { it.id }.toSet()
        val branchIds = trace.branches.map { it.id }.toSet()
        trace.frames.forEach { f ->
            f.ioRef?.let { assertTrue(it in ioIds, "frame ${f.id} ioRef=$it has no IoEvent") }
            f.branchRef?.let { assertTrue(it in branchIds, "frame ${f.id} branchRef=$it has no BranchHit") }
        }
    }

    @Test
    fun `error variant fails at the gateway charge and round-trips`() {
        assertTrue(error.outcome is Outcome.Error)
        val err = error.outcome as Outcome.Error
        assertEquals(16, err.atFrameId)
        assertTrue(err.message.contains("declined", ignoreCase = true))
        assertEquals(error, TraceJson.decode(TraceJson.encode(error)))
    }
}
