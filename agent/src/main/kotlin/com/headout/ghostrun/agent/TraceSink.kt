package com.headout.ghostrun.agent

import com.headout.ghostrun.mapping.RequestMapping
import com.headout.ghostrun.store.RequestMappingStore
import com.headout.ghostrun.store.TraceStore
import com.headout.ghostrun.store.mergeFragment
import com.headout.ghostrun.trace.Trace
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * Where an assembled [Trace] goes when a request finishes. Pluggable so production ships to Mongo while
 * tests capture in memory.
 */
fun interface TraceSink {
    fun flush(trace: Trace)

    fun flushMapping(mapping: RequestMapping) { /* optional */ }
}

/** No-op sink — used when no Mongo URI is configured, so the agent stays harmless. */
object NoopSink : TraceSink {
    override fun flush(trace: Trace) { /* drop */ }
}

/**
 * Persists each finished trace via the shared [TraceStore]. The store is opened lazily and reused; any
 * write failure is swallowed (a debugger sink must never break the host service).
 */
class MongoSink(
    private val uri: String,
    private val dbName: String = System.getenv("GHOSTRUN_MONGO_DB") ?: "ghostrun",
) : TraceSink, AutoCloseable {

    private val store: TraceStore by lazy { TraceStore(uri = uri, dbName = dbName) }
    private val mappingStore: RequestMappingStore by lazy { RequestMappingStore(uri = uri, dbName = dbName) }
    private val writer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ghostrun-mongo-writer").apply {
            isDaemon = true
        }
    }
    private val pending = ConcurrentHashMap<String, PendingTrace>()

    private data class PendingTrace(
        var trace: Trace,
        var future: ScheduledFuture<*>? = null,
    )

    override fun flush(trace: Trace) {
        val requestId = trace.requestId
        val holder = pending.compute(requestId) { _, existing ->
            if (existing == null) {
                PendingTrace(trace)
            } else {
                existing.future?.cancel(false)
                existing.trace = existing.trace.mergeFragment(trace)
                existing
            }
        } ?: return
        holder.future = writer.schedule({ writePending(requestId) }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun writePending(requestId: String) {
        val holder = pending.remove(requestId) ?: return
        try {
            store.saveFragment(holder.trace)
        } catch (t: Throwable) {
            System.err.println("[ghostrun] failed to persist trace $requestId: ${t.message}")
        }
    }

    override fun flushMapping(mapping: RequestMapping) {
        writer.execute {
            try {
                mappingStore.save(mapping)
            } catch (t: Throwable) {
                System.err.println("[ghostrun] failed to persist request mapping ${mapping.requestId}: ${t.message}")
            }
        }
    }


    override fun close() {
        try {
            pending.keys.toList().forEach { requestId ->
                pending[requestId]?.future?.cancel(false)
                writePending(requestId)
            }
            writer.shutdown()
            writer.awaitTermination(5, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            // ignore
        }
        try {
            store.close()
        } catch (_: Throwable) {
            // ignore
        }
        try {
            mappingStore.close()
        } catch (_: Throwable) {
            // ignore
        }
    }

    companion object {
        private const val FLUSH_DELAY_MS = 750L
    }
}

/** Keeps every flushed trace in memory for assertions. Thread-safe. */
class CapturingSink : TraceSink {
    private val traces = CopyOnWriteArrayList<Trace>()
    private val mappings = CopyOnWriteArrayList<RequestMapping>()

    override fun flush(trace: Trace) {
        traces.add(trace)
    }

    override fun flushMapping(mapping: RequestMapping) {
        mappings.add(mapping)
    }

    fun all(): List<Trace> = traces.toList()

    fun allMappings(): List<RequestMapping> = mappings.toList()

    fun last(): Trace? = traces.lastOrNull()

    fun lastMapping(): RequestMapping? = mappings.lastOrNull()

    fun byRequestId(requestId: String): Trace? = traces.lastOrNull { it.requestId == requestId }

    fun mappingByRequestId(requestId: String): RequestMapping? =
        mappings.lastOrNull { it.requestId == requestId }

    fun clear() {
        traces.clear()
        mappings.clear()
    }
}
