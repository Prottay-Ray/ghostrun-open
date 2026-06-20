package com.headout.ghostrun.llm

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Live Ollama Cloud call. Gated on [OllamaCloudClient.API_KEY_ENV] (same pattern as the live Mongo
 * test) so `:core:test` stays green without a key.
 */
class OllamaCloudClientLiveTest {

    @Test
    fun `completes a prompt against Ollama Cloud`() {
        val key = System.getenv(OllamaCloudClient.API_KEY_ENV)
        assumeTrue(!key.isNullOrBlank(), "${OllamaCloudClient.API_KEY_ENV} not set — skipping live LLM test")

        val reply = OllamaCloudClient(apiKey = key!!).complete("Reply with exactly: PONG")
        assertTrue(reply.isNotBlank(), "expected a non-empty completion")
    }
}
