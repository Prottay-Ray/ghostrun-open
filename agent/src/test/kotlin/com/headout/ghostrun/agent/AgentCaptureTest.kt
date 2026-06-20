package com.headout.ghostrun.agent

import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.sample.CheckoutRequest
import com.headout.ghostrun.sample.SampleCheckoutService
import com.headout.ghostrun.agent.cfg.AnalysisRegistry
import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.Trace
import kotlinx.serialization.json.JsonPrimitive
import net.bytebuddy.agent.ByteBuddyAgent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Runtime-attach capture test: self-attaches via ByteBuddyAgent (needs -Djdk.attach.allowAttachSelf=true,
 * set in the test task), installs GhostRun against the fixture package with a CapturingSink, then drives
 * the fixture and asserts a valid nested Trace AND real branch coverage + a CFG bundle that joins 1:1.
 */
class AgentCaptureTest {

    private val sink get() = SINK

    @BeforeEach
    fun setUp() {
        // NOTE: install happens ONCE in @BeforeAll. Re-installing per test would stack additional
        // transformers and trigger repeated retransforms, double-probing already-loaded targets.
        // Here we only clear per-request buffers and the captured traces.
        Recorder.reset()
        SINK.clear()
    }

    @AfterEach
    fun tearDown() {
        MDC.clear()
        Recorder.reset()
    }

    companion object {
        private val SINK = CapturingSink()

        @JvmStatic
        @BeforeAll
        fun installOnce() {
            val inst = ByteBuddyAgent.install()
            val config = AgentConfig(
                packages = listOf("com.headout.ghostrun.sample"),
                mdcKey = "requestId",
                repo = "ghostrun-agent-test",
                sha = "test-sha",
            )
            GhostRunAgent.install(config, SINK, inst)
        }
    }

    private fun runCheckout(requestId: String, cardCountry: String): Trace {
        MDC.put("requestId", requestId)
        try {
            SampleCheckoutService().checkout(
                CheckoutRequest(amount = 25_000, cardCountry = cardCountry, currency = "USD"),
            )
        } finally {
            MDC.remove("requestId")
        }
        return assertNotNull(sink.byRequestId(requestId), "expected a flushed trace for $requestId")
    }

    @Test
    fun `application supplied identifiers are persisted with the request mapping`() {
        runCheckout("cap-mapping", "GB")

        val mapping = assertNotNull(sink.mappingByRequestId("cap-mapping"))
        assertEquals("ghostrun-agent-test", mapping.repo)
        assertEquals("test-sha", mapping.sourceCommitSha)
        assertEquals(listOf("booking-fixture"), mapping.identifiers["bookingId"])
        assertEquals(listOf("GB"), mapping.identifiers["cardCountry"])
    }

    @Test
    fun `captures a nested trace for an instrumented service`() {
        val trace = runCheckout("cap-test-1", "FR")

        assertEquals("ghostrun-agent-test", trace.repo)
        assertEquals("test-sha", trace.sourceCommitSha)
        assertEquals(Outcome.Success, trace.outcome)

        assertTrue(trace.frames.size >= 4, "expected >= 4 frames, got ${trace.frames.map { it.methodSig }}")
        assertTrue(trace.callTree.isNotEmpty(), "call tree should be non-empty")
        val root = trace.callTree.first()
        assertTrue(root.methodSig.contains("checkout"), "root should be checkout, was ${root.methodSig}")
        assertTrue(root.children.isNotEmpty(), "checkout should have nested child calls")

        val containsCardCountry = trace.frames.any { frame ->
            frame.locals.values.any { it is JsonPrimitive && it.content == "FR" } ||
                frame.locals.values.any { v -> v.toString().contains("\"cardCountry\":\"FR\"") }
        }
        assertTrue(containsCardCountry, "expected captured cardCountry=FR in locals")
    }

    @Test
    fun `frames carry real source coordinates`() {
        val trace = runCheckout("cap-coords", "FR")
        // At least the application frames should now have a real .kt source file and a line > 0
        // (replacing the old <SimpleName>.kt / 0 placeholders) once their analysis is registered.
        val appFrames = trace.frames.filter { it.methodSig.contains("SampleCheckoutService") }
        assertTrue(appFrames.isNotEmpty())
        assertTrue(
            appFrames.all { it.sourceFile.isNotBlank() && it.line > 0 },
            "expected real sourceFile+line>0, got ${appFrames.map { it.sourceFile to it.line }}",
        )
    }

    @Test
    fun `branches are non-empty and join the agent-emitted CFG bundle`() {
        val trace = runCheckout("cap-branches", "FR")
        val bundle = assertNotNull(trace.cfg, "trace should embed the request-local CFG slice")
        assertEquals(bundle, Recorder.lastBundle)

        assertTrue(trace.branches.isNotEmpty(), "expected captured branches, got none")

        for (hit in trace.branches) {
            // every BranchHit.branchId is present as a branch node in the bundle
            val node = assertNotNull(
                bundle.nodeByBranchId(hit.branchId),
                "BranchHit ${hit.branchId} has no matching CFG node",
            )
            // every taken value equals one of that node's edge labels
            val labels = node.outgoing.map { it.label }.toSet()
            assertTrue(
                hit.taken in labels,
                "taken='${hit.taken}' not in edge labels $labels for ${hit.branchId}",
            )
        }
    }

    @Test
    fun `branch decisions emit chronological decision and path-entry frames`() {
        val trace = runCheckout("cap-branch-frames", "FR")
        val routeEntry = trace.frames.withIndex().firstOrNull {
            it.value.methodSig.contains("routeProcessor") && it.value.locals.containsKey("cardCountry")
        }
        assertNotNull(routeEntry, "routeProcessor method-entry frame should be captured")

        val branchRef = assertNotNull(routeEntry.value.branchRef, "routeProcessor entry should point to its first branch")
        val hit = assertNotNull(trace.branches.firstOrNull { it.id == branchRef })
        val framesForBranch = trace.frames.withIndex().filter { it.value.branchRef == branchRef }

        assertTrue(
            framesForBranch.size >= 3,
            "expected method-entry, decision, and path-entry frames for branch $branchRef, got $framesForBranch",
        )
        val decision = assertNotNull(
            framesForBranch.firstOrNull { it.index > routeEntry.index && it.value.line == hit.line },
            "a decision frame should appear after method entry at the branch line",
        )
        val path = assertNotNull(
            framesForBranch.firstOrNull { it.index > decision.index },
            "a path-entry frame should appear after the decision frame",
        )

        assertTrue(routeEntry.index < decision.index, "method entry must precede branch decision")
        assertTrue(decision.index < path.index, "branch decision must precede entered path")
    }

    @Test
    fun `captured locals use readable object roots instead of synthetic arg names`() {
        val trace = runCheckout("cap-locals", "FR")
        val keys = trace.frames.flatMap { it.locals.keys }
        assertTrue(keys.none { it.matches(Regex("arg\\d+")) }, "locals should not expose synthetic arg names: $keys")
        assertTrue(keys.any { it == "request" || it == "checkoutRequest" }, "expected a readable request object root: $keys")
        assertTrue(
            trace.frames.any { frame -> frame.locals.values.any { it.toString().contains("\"cardCountry\":\"FR\"") } },
            "request object should expand to cardCountry in the variables tree",
        )
    }

    @Test
    fun `method return emits a return-line frame with return value`() {
        val trace = runCheckout("cap-return-line", "FR")
        val returnFrame = trace.frames.firstOrNull {
            it.methodSig.contains("approve") && it.locals.containsKey("return")
        }
        assertNotNull(returnFrame, "approve should emit a return-line frame carrying the return value")
        assertTrue(returnFrame.line > 0, "return-line frame should have a real source line: $returnFrame")
    }

    @Test
    fun `captures real data class methods but suppresses generated value accessors`() {
        val trace = runCheckout("cap-value-filter", "FR")
        val methodSigs = trace.frames.map { it.methodSig }

        assertTrue(
            methodSigs.any { it.contains("CheckoutRequest.riskBucket") },
            "real methods declared on data classes should be captured: $methodSigs",
        )
        assertTrue(
            methodSigs.none {
                it.contains("CheckoutRequest.get") ||
                    it.contains("CheckoutRequest.component") ||
                    it.contains("CheckoutRequest.copy") ||
                    it.contains("CheckoutRequest.toString") ||
                    it.contains("CheckoutRequest.hashCode") ||
                    it.contains("CheckoutRequest.equals")
            },
            "generated data-class value methods should not be frames: $methodSigs",
        )
    }

    @Test
    fun `same requestId on different threads produces independent fragments`() {
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)

        repeat(2) { i ->
            Thread {
                MDC.put("requestId", "cap-concurrent")
                try {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    SampleCheckoutService().checkoutWithPause(
                        CheckoutRequest(
                            amount = 25_000,
                            cardCountry = if (i == 0) "FR" else "GB",
                            currency = "USD",
                            bookingId = "booking-$i",
                        ),
                        pauseMillis = 25,
                    )
                } finally {
                    MDC.clear()
                    done.countDown()
                }
            }.start()
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS), "worker threads did not become ready")
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS), "worker threads did not finish")

        val fragments = sink.all().filter { it.requestId == "cap-concurrent" }
        assertEquals(2, fragments.size, "same requestId on different threads should flush two independent fragments")
        assertTrue(fragments.all { it.callTree.isNotEmpty() && it.frames.isNotEmpty() })
    }

    @Test
    fun `branch outcome flips with the input`() {
        // routeProcessor: `if (cardCountry in EEA_COUNTRIES)` — FR is in the set, GB is not. The taken
        // edge label for that branch must differ between the two runs (one TRUE, one FALSE).
        val frTrace = runCheckout("cap-fr", "FR")
        sink.clear()
        Recorder.reset()
        val gbTrace = runCheckout("cap-gb", "GB")

        val frRoute = routeBranchTaken(frTrace)
        val gbRoute = routeBranchTaken(gbTrace)
        assertNotNull(frRoute, "FR run should record the routeProcessor branch")
        assertNotNull(gbRoute, "GB run should record the routeProcessor branch")
        assertTrue(
            frRoute != gbRoute,
            "routeProcessor branch should flip TRUE/FALSE between FR and GB, got FR=$frRoute GB=$gbRoute",
        )
        assertTrue(frRoute in setOf("TRUE", "FALSE") && gbRoute in setOf("TRUE", "FALSE"))
    }

    /**
     * The `taken` label of the branch decided inside `routeProcessor` (the only branch in that method).
     * We find the routeProcessor frame, follow its `branchRef` to the BranchHit, and read `taken`.
     */
    private fun routeBranchTaken(trace: Trace): String? {
        val frame = trace.frames.firstOrNull { it.methodSig.contains("routeProcessor") } ?: return null
        val ref = frame.branchRef ?: return null
        return trace.branches.firstOrNull { it.id == ref }?.taken
    }
}
