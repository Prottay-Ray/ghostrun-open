package com.headout.ghostrun.store

import com.headout.ghostrun.trace.TraceFixtures
import com.headout.ghostrun.trace.TraceJson

/**
 * Dev utility (not a test): write the canonical demo trace to Mongo with a stable `_id`, read it
 * back, and print the stored JSON shape. Lets a human eyeball the nested document and browse it in
 * the Atlas UI. Run via `./gradlew :core:verifyStore`. Phase 1 replaces the fixture with the full seed.
 */
fun main() {
    val trace = TraceFixtures.sampleTrace() // stable _id = demo-fr-uk-card-0001
    TraceStore().use { store ->
        store.save(trace)
        val loaded = store.load(trace.requestId)
            ?: error("could not read back ${trace.requestId} — save failed?")
        check(loaded == trace) { "round-trip mismatch for ${trace.requestId}" }
        println("✓ wrote + read back trace _id=${trace.requestId} from Mongo")
        println("---- stored document (nested JSON) ----")
        println(TraceJson.pretty.encodeToString(com.headout.ghostrun.trace.Trace.serializer(), loaded))
    }
}
