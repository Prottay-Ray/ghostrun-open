package com.headout.ghostrun.llm

import com.headout.ghostrun.seed.SeedCheckoutTrace
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TraceExplainerTest {

    /** Fake LLM that records the last prompt and counts calls. */
    private class FakeLlm(val reply: String = "explained") : LlmClient {
        override val name = "fake"
        var calls = 0
        var lastPrompt: String = ""
        override fun complete(prompt: String): String {
            calls++; lastPrompt = prompt; return reply
        }
    }

    private fun freshCache() = NarrationCache(Files.createTempDirectory("ghostrun-llm-cache"))

    @Test
    fun `prompt injects branch drivenBy values and forbids path inference`() {
        val fake = FakeLlm()
        TraceExplainer(fake, freshCache()).narrate(SeedCheckoutTrace.success())

        val prompt = fake.lastPrompt
        // Grounding contract present.
        assertTrue(prompt.contains("Never invent"), "prompt must forbid inventing facts")
        assertTrue(prompt.contains("Do not infer or reconstruct the execution path"), "must forbid path inference")
        // Real captured values injected (drivenBy), not just condition text.
        assertTrue(prompt.contains("cardCountry=GB"), "prompt must include the real drivenBy value cardCountry=GB")
        assertTrue(prompt.contains("RISKIFIED_SHADOW_MODE_CALL=true"), "prompt must include the shadow flag value")
        assertTrue(prompt.contains("PaymentService.kt:790"), "prompt must cite real branch source locations")
    }

    @Test
    fun `result is cached - the LLM is not called twice for the same request and kind`() {
        val fake = FakeLlm()
        val explainer = TraceExplainer(fake, freshCache())
        val trace = SeedCheckoutTrace.success()
        val first = explainer.narrate(trace)
        val second = explainer.narrate(trace)
        assertEquals(first, second)
        assertEquals(1, fake.calls, "narration should be served from cache on the second call")
    }

    @Test
    fun `falls back to a factual summary when no LLM is configured`() {
        val summary = TraceExplainer(llm = null, cache = freshCache()).narrate(SeedCheckoutTrace.success())
        assertTrue(summary.contains("cardCountry=GB"), "fallback must include real captured branch values")
        assertTrue(summary.contains("isInEEA"), "fallback must summarize real branch conditions")
        assertTrue(summary.contains("SUCCESS"))
    }

    @Test
    fun `root-cause prompt names the failing outcome for the error variant`() {
        val fake = FakeLlm()
        TraceExplainer(fake, freshCache()).rootCause(SeedCheckoutTrace.error())
        assertTrue(fake.lastPrompt.contains("declined", ignoreCase = true), "root-cause prompt must include the error message")
    }

    @Test
    fun `fallback when the LLM throws never propagates the error`() {
        val throwing = object : LlmClient {
            override val name = "boom"
            override fun complete(prompt: String): String = throw RuntimeException("network down")
        }
        val out = TraceExplainer(throwing, freshCache()).narrate(SeedCheckoutTrace.success())
        assertTrue(out.contains("SUCCESS"), "must serve the factual fallback, not throw")
    }
}
