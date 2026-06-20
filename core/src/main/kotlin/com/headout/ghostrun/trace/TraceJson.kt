package com.headout.ghostrun.trace

import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

/**
 * Canonical JSON config for traces. Used for:
 *  - Mongo persistence (kotlinx-JSON string -> org.bson.Document.parse), and
 *  - the plugin's local JSON cache / offline demo export.
 *
 * Rules that matter for round-tripping:
 *  - [Json.ignoreUnknownKeys]: Mongo adds `_id` on load; we skip it when decoding.
 *  - [Json.encodeDefaults]: keep optional fields (e.g. empty maps, null refs) explicit.
 *  - `classDiscriminator = "type"`: [Outcome] is sealed; "type" reads cleanly in a Mongo doc.
 */
object TraceJson {
    val compact: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
        classDiscriminator = "type"
    }

    val pretty: Json = Json(from = compact) {
        prettyPrint = true
    }

    fun encode(trace: Trace): String = compact.encodeToString(Trace.serializer(), trace)

    fun decode(jsonText: String): Trace = compact.decodeFromString(Trace.serializer(), jsonText)
}

/**
 * Local JSON file cache — the offline fallback. Pre-export the demo trace so replay survives
 * a network blip with no Mongo connection.
 */
object TraceJsonFile {
    fun export(trace: Trace, path: Path) {
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(path, TraceJson.pretty.encodeToString(Trace.serializer(), trace))
    }

    fun import(path: Path): Trace = TraceJson.decode(Files.readString(path))
}
