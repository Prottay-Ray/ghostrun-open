package com.headout.ghostrun.store

import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.cfg.CfgMethod
import com.headout.ghostrun.cfg.CfgNode
import com.headout.ghostrun.trace.CallNode
import com.headout.ghostrun.trace.Frame
import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.Trace
import com.headout.ghostrun.trace.TraceJson
import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.kotlin.client.MongoClient
import org.bson.Document
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings

/**
 * Mongo-backed trace store. One document per request, `_id == requestId`.
 *
 * Persistence strategy: encode the [Trace] with [TraceJson] to a JSON string, parse it into a
 * nested [org.bson.Document] (so the doc is human-readable/queryable in Mongo, not an opaque blob),
 * stamp `_id`, and upsert. On load we render the document back to relaxed JSON and decode. This is
 * lossless for arbitrary nested [com.headout.ghostrun.trace.JsonValue]s and needs no POJO codec.
 *
 * Connection string comes from [uri] (defaults to env `GHOSTRUN_MONGO_URI`; cloud Mongo/Atlas,
 * user-provided).
 */
class TraceStore(
    uri: String = requireUri(),
    dbName: String = System.getenv("GHOSTRUN_MONGO_DB") ?: "ghostrun",
    collectionName: String = "traces",
) : AutoCloseable {

    private val client = MongoClient.create(uri)
    private val collection = client.getDatabase(dbName).getCollection<Document>(collectionName)

    fun save(trace: Trace) {
        replace(trace)
    }

    /**
     * Append a completed capture fragment to an existing request trace. This is the agent write path.
     *
     * A single logical request can produce multiple captured fragments when work resumes in coroutines or
     * post-request async tasks with the same MDC requestId. Replacing the document would lose the main
     * request replay; merging keeps all fragments in one trace document for plugin/LLM consumption.
     */
    fun saveFragment(trace: Trace) {
        val existing = load(trace.requestId)
        replace(if (existing == null) trace else existing.mergeFragment(trace))
    }

    private fun replace(trace: Trace) {
        val doc = Document.parse(TraceJson.encode(trace))
        doc["_id"] = trace.requestId
        collection.replaceOne(
            Filters.eq("_id", trace.requestId),
            doc,
            ReplaceOptions().upsert(true),
        )
    }

    fun load(requestId: String): Trace? {
        val doc = collection.find(Filters.eq("_id", requestId)).firstOrNull() ?: return null
        return TraceJson.decode(doc.toJson(RELAXED))
    }

    override fun close() = client.close()

    companion object {
        /** Relaxed mode keeps numbers/strings as plain JSON so they decode back cleanly. */
        private val RELAXED: JsonWriterSettings =
            JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()

        const val MONGO_URI_ENV = "GHOSTRUN_MONGO_URI"

        private fun requireUri(): String =
            System.getenv(MONGO_URI_ENV)
                ?: error("$MONGO_URI_ENV is not set; provide a cloud Mongo/Atlas connection string")
    }
}

fun Trace.mergeFragment(fragment: Trace): Trace {
    require(requestId == fragment.requestId) { "Cannot merge different requestIds: $requestId vs ${fragment.requestId}" }

    val frameOffset = frames.nextFrameId()
    val branchOffset = branches.nextBranchId()
    val ioOffset = io.nextIoId()

    val remappedFrames = fragment.frames.map { frame ->
        frame.copy(
            id = frame.id + frameOffset,
            ioRef = frame.ioRef?.let { it + ioOffset },
            branchRef = frame.branchRef?.let { it + branchOffset },
        )
    }
    val remappedBranches = fragment.branches.map { it.copy(id = it.id + branchOffset) }
    val remappedIo = fragment.io.map { it.copy(id = it.id + ioOffset) }
    val remappedCallTree = fragment.callTree.map { it.remapFrameIds(frameOffset) }

    return copy(
        startedAt = minOf(startedAt, fragment.startedAt),
        outcome = outcome.merge(fragment.outcome, frameOffset),
        frames = frames + remappedFrames,
        callTree = callTree + remappedCallTree,
        branches = branches + remappedBranches,
        io = io + remappedIo,
        cfg = cfg.merge(fragment.cfg),
    )
}

private fun List<Frame>.nextFrameId(): Int = maxOfOrNull { it.id }?.plus(1) ?: 0
private fun List<com.headout.ghostrun.trace.BranchHit>.nextBranchId(): Int = maxOfOrNull { it.id }?.plus(1) ?: 0
private fun List<com.headout.ghostrun.trace.IoEvent>.nextIoId(): Int = maxOfOrNull { it.id }?.plus(1) ?: 0

private fun CallNode.remapFrameIds(offset: Int): CallNode =
    copy(entryFrameId = entryFrameId + offset, children = children.map { it.remapFrameIds(offset) })

private fun Outcome.merge(incoming: Outcome, incomingFrameOffset: Int): Outcome = when {
    this is Outcome.Error -> this
    incoming is Outcome.Error -> incoming.copy(atFrameId = incoming.atFrameId + incomingFrameOffset)
    else -> Outcome.Success
}

private fun CfgBundle?.merge(incoming: CfgBundle?): CfgBundle? {
    if (this == null) return incoming
    if (incoming == null) return this

    val methodsBySig = LinkedHashMap<String, CfgMethod>()
    methods.forEach { methodsBySig[it.methodSig] = it }
    incoming.methods.forEach { next ->
        val existing = methodsBySig[next.methodSig]
        methodsBySig[next.methodSig] = if (existing == null) {
            next
        } else {
            existing.copy(nodes = existing.nodes.mergeNodes(next.nodes))
        }
    }
    return copy(methods = methodsBySig.values.toList())
}

private fun List<CfgNode>.mergeNodes(incoming: List<CfgNode>): List<CfgNode> {
    val byId = LinkedHashMap<String, CfgNode>()
    forEach { byId[it.id] = it }
    incoming.forEach { byId.putIfAbsent(it.id, it) }
    return byId.values.toList()
}
