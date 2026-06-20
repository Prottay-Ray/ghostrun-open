package com.headout.ghostrun.store

import com.headout.ghostrun.trace.BranchHit
import com.headout.ghostrun.trace.CallNode
import com.headout.ghostrun.trace.Frame
import com.headout.ghostrun.trace.IoEvent
import com.headout.ghostrun.trace.IoKind
import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.Trace
import com.headout.ghostrun.trace.TraceFixtures
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TraceFragmentMergeTest {

    @Test
    fun `later async fragment is appended instead of replacing the main request replay`() {
        val main = TraceFixtures.sampleTrace().copy(requestId = "req-merge")
        val async = asyncFragment(requestId = "req-merge")

        val merged = main.mergeFragment(async)

        assertEquals(main.frames.size + 1, merged.frames.size)
        assertTrue(
            merged.frames.any { it.methodSig.contains("PaymentService.initiatePayment") },
            "main request frames must be retained",
        )
        val asyncFrame = assertNotNull(
            merged.frames.firstOrNull { it.methodSig.contains("invokeSuspend") },
            "async fragment frame must be appended",
        )
        assertEquals(3, asyncFrame.id)
        assertEquals(4, asyncFrame.ioRef)
        assertEquals(3, asyncFrame.branchRef)

        assertEquals(main.branches.size + 1, merged.branches.size)
        assertEquals(main.io.size + 1, merged.io.size)
        assertEquals(Outcome.Success, merged.outcome)
    }

    @Test
    fun `error fragment remaps its failure frame id`() {
        val main = TraceFixtures.sampleTrace().copy(requestId = "req-error-merge")
        val async = asyncFragment(requestId = "req-error-merge")
            .copy(outcome = Outcome.Error("post-payment failure", atFrameId = 0))

        val merged = main.mergeFragment(async)

        val outcome = assertNotNull(merged.outcome as? Outcome.Error)
        assertEquals(3, outcome.atFrameId)
    }

    private fun asyncFragment(requestId: String): Trace {
        val io = IoEvent(
            id = 0,
            kind = IoKind.HTTP,
            label = "POST watson/post-payment",
            request = JsonObject(emptyMap()),
            response = JsonPrimitive("OK"),
        )
        val branch = BranchHit(
            id = 0,
            branchId = "PaymentService.kt:911:switch:0",
            sourceFile = "PaymentService.kt",
            line = 911,
            conditionText = "SWITCH @PaymentService.PaymentService.kt:911",
            taken = "0",
            drivenBy = mapOf("unit" to JsonPrimitive("Unit")),
        )
        val frame = Frame(
            id = 0,
            sourceFile = "PaymentService.kt",
            line = 911,
            methodSig = "PaymentService\$sendPostPaymentTransactionStatusToWatson\$1.invokeSuspend(java.lang.Object)",
            locals = mapOf("unit" to JsonPrimitive("Unit")),
            ioRef = 0,
            branchRef = 0,
        )
        return Trace(
            requestId = requestId,
            repo = "wall-street",
            sourceCommitSha = "62efcf97",
            startedAt = 1_718_600_100_000L,
            outcome = Outcome.Success,
            frames = listOf(frame),
            callTree = listOf(CallNode(entryFrameId = 0, methodSig = frame.methodSig)),
            branches = listOf(branch),
            io = listOf(io),
        )
    }
}
