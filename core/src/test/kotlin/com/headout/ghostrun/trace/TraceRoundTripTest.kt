package com.headout.ghostrun.trace

import org.bson.Document
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.nio.file.Files

class TraceRoundTripTest {

    private val relaxed: JsonWriterSettings =
        JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()

    @Test
    fun `JSON round-trip is lossless`() {
        val trace = TraceFixtures.sampleTrace()
        val back = TraceJson.decode(TraceJson.encode(trace))
        assertEquals(trace, back, "Trace must survive a JSON encode/decode unchanged")
    }

    @Test
    fun `BSON document round-trip is lossless`() {
        // Mirrors exactly what TraceStore does, minus the network I/O:
        // encode -> Document.parse (BSON) -> stamp _id -> render relaxed JSON -> decode.
        val trace = TraceFixtures.sampleTrace()

        val doc = Document.parse(TraceJson.encode(trace))
        doc["_id"] = trace.requestId

        val back = TraceJson.decode(doc.toJson(relaxed))
        assertEquals(trace, back, "Trace must round-trip through a BSON Document without loss")
    }

    @Test
    fun `error variant round-trips with its sealed outcome`() {
        val trace = TraceFixtures.errorVariant()
        val doc = Document.parse(TraceJson.encode(trace)).also { it["_id"] = trace.requestId }
        val back = TraceJson.decode(doc.toJson(relaxed))
        assertEquals(trace.outcome, back.outcome)
        assertTrue(back.outcome is Outcome.Error)
    }

    @Test
    fun `every trace carries repo and sourceCommitSha`() {
        val trace = TraceFixtures.sampleTrace()
        assertTrue(trace.repo.isNotBlank(), "repo must be set for source-version pinning")
        assertTrue(trace.sourceCommitSha.isNotBlank(), "sourceCommitSha must be set for source-version pinning")
    }

    @Test
    fun `branchId is unique per BranchHit and joinable via the stable scheme`() {
        val trace = TraceFixtures.sampleTrace()
        val ids = trace.branches.map { it.branchId }
        assertEquals(ids.size, ids.toSet().size, "branchIds must be unique within a trace")
        // Stable scheme contract: "{sourceFile}:{line}:{branchKind}:{ordinal}"
        trace.branches.forEach { hit ->
            assertEquals(
                BranchId.of(hit.sourceFile, hit.line, branchKind = "if"),
                hit.branchId,
                "branchId must be built through BranchId.of for a 1:1 CFG join",
            )
        }
    }

    @Test
    fun `local JSON file cache round-trips`() {
        val trace = TraceFixtures.sampleTrace()
        val tmp = Files.createTempFile("ghostrun-trace", ".json")
        try {
            TraceJsonFile.export(trace, tmp)
            assertEquals(trace, TraceJsonFile.import(tmp))
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
