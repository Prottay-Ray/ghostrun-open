package com.headout.ghostrun.store

import com.headout.ghostrun.trace.TraceFixtures
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Live Mongo round-trip. Gated on [TraceStore.MONGO_URI_ENV] being set (same pattern the plan uses
 * for the LLM test). Without a connection string this test is skipped, so `./gradlew :core:test`
 * stays green on a machine with no Mongo.
 */
class TraceStoreLiveTest {

    @Test
    fun `save then load round-trips against a live Mongo`() {
        val uri = System.getenv(TraceStore.MONGO_URI_ENV)
        assumeTrue(uri != null && uri.isNotBlank(), "${TraceStore.MONGO_URI_ENV} not set — skipping live Mongo test")

        val trace = TraceFixtures.sampleTrace().copy(requestId = "ghostrun-it-${System.currentTimeMillis()}")
        TraceStore(uri = uri!!).use { store ->
            store.save(trace)
            val loaded = store.load(trace.requestId)
            assertNotNull(loaded, "trace should be readable back from Mongo")
            assertEquals(trace, loaded)
        }
    }
}
