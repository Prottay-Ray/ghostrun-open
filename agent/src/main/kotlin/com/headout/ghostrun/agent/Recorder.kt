package com.headout.ghostrun.agent

import com.headout.ghostrun.agent.cfg.AnalysisRegistry
import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.mapping.RequestMapping
import com.headout.ghostrun.trace.BranchHit
import com.headout.ghostrun.trace.CallNode
import com.headout.ghostrun.trace.Frame
import com.headout.ghostrun.trace.IoEvent
import com.headout.ghostrun.trace.IoKind
import com.headout.ghostrun.trace.JsonValue
import com.headout.ghostrun.trace.Outcome
import com.headout.ghostrun.trace.Trace
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonPrimitive

/**
 * Runtime singleton that turns inlined-advice callbacks into a [Trace].
 *
 * Lives on the agent/system classloader (advice classes, which are inlined into target methods, only call
 * its static-style entry points). State is keyed by the correlation id read from SLF4J MDC under
 * [AgentConfig.mdcKey], so concurrent requests on different threads stay isolated.
 *
 * Capture model: method enter/exit + I/O snapshots + block probes. When a request's call depth returns
 * to zero the buffer is assembled into a [Trace] with a compact request-local CFG slice, handed to the
 * [TraceSink], then dropped.
 *
 * Every public method is exception-safe: instrumented code must never break because capture failed.
 */
object Recorder {

    // ---- configured at agent startup -------------------------------------------------------------

    @Volatile private var config: AgentConfig = AgentConfig(packages = emptyList())
    @Volatile private var sink: TraceSink = NoopSink
    @Volatile private var serializer: ValueSerializer = ValueSerializer()

    // Cached reflective handle to org.slf4j.MDC.get(String). Null until resolved; ABSENT marks "no slf4j".
    @Volatile private var mdcGet: Method? = null
    @Volatile private var mdcResolved = false

    fun configure(config: AgentConfig, sink: TraceSink) {
        this.config = config
        this.sink = sink
        this.serializer = ValueSerializer(
            maxDepth = config.maxDepth,
            maxCollectionSize = config.maxCollectionSize,
            maxStringLength = config.maxStringLength,
        )
    }

    /** Test/diagnostic reset. */
    fun reset() {
        buffers.clear()
        lastBundle = null
    }

    /**
     * The last request-local CFG bundle the Recorder embedded at flush — exposed so the capture test can
     * assert the agent-emitted graph joins the trace's BranchHits even without a live Mongo.
     */
    @Volatile
    var lastBundle: CfgBundle? = null
        private set

    // ---- per-fragment capture state --------------------------------------------------------------

    internal data class BufferKey(val requestId: String, val threadId: Long)

    internal class Buffer(val requestId: String) {
        val startedAt: Long = System.currentTimeMillis()
        val frames = ArrayList<Frame>()
        val branches = ArrayList<BranchHit>()
        val io = ArrayList<IoEvent>()
        val identifiers = LinkedHashMap<String, LinkedHashSet<String>>()

        // Call-tree assembly: a mutable node mirrors each CallNode; we link children as calls nest.
        val rootNodes = ArrayList<MutableNode>()
        val stack = ArrayDeque<MutableNode>()

        // frameId -> methodKey (so we can look up the cached MethodAnalysis at flush).
        val frameMethodKey = HashMap<Int, String>()
        // method-entry frameId -> branch decisions waiting for the next executed successor block.
        val pendingBranches = HashMap<Int, ArrayDeque<PendingBranch>>()
        // method-entry frameId -> return-line frame emitted for the executed return block.
        val returnFrameByEntry = HashMap<Int, Int>()

        var depth: Int = 0
        var errorMessage: String? = null
        var errorFrameId: Int = -1

        val frameSeq = AtomicInteger(0)
        val ioSeq = AtomicInteger(0)
        val branchSeq = AtomicInteger(0)
    }

    internal class MutableNode(val entryFrameId: Int, val methodSig: String) {
        val children = ArrayList<MutableNode>()
        fun freeze(): CallNode = CallNode(entryFrameId, methodSig, children.map { it.freeze() })
    }

    /** Token handed back to advice on enter and passed to exit. Opaque to advice. */
    class Token internal constructor(
        internal val key: BufferKey,
        internal val frameId: Int,
        internal val node: MutableNode,
    )

    internal data class PendingBranch(
        val branchId: String,
        val decisionFrameId: Int,
        val drivenBy: Map<String, JsonValue>,
    )

    private val buffers = ConcurrentHashMap<BufferKey, Buffer>()

    /**
     * Re-entrancy guard. When we serialize a captured argument we call the target's getters reflectively;
     * if the target class is itself instrumented those getters re-enter the advice. We set this flag while
     * inside a Recorder body so those nested advice calls become no-ops and never corrupt the call stack.
     * (Real business sub-calls happen AFTER onEnter returns, so they are still captured normally.)
     */
    private val inRecorder = ThreadLocal.withInitial { false }

    // ---- advice entry points ---------------------------------------------------------------------

    fun onEnter(
        methodSig: String,
        sourceFile: String,
        line: Int,
        args: Array<Any?>?,
        paramNames: Array<String>?,
    ): Token? = onEnter(methodSig, sourceFile, line, args, paramNames, methodKey = null)

    fun onEnter(
        methodSig: String,
        sourceFile: String,
        line: Int,
        args: Array<Any?>?,
        paramNames: Array<String>?,
        methodKey: String?,
    ): Token? {
        if (inRecorder.get()) return null
        inRecorder.set(true)
        return try {
            if (methodKey != null && AnalysisRegistry.isSuppressed(methodKey)) return null
            val requestId = currentRequestId() ?: return null
            val key = currentBufferKey(requestId)
            val buffer = buffers.computeIfAbsent(key) { Buffer(requestId) }
            synchronized(buffer) {
                val frameId = buffer.frameSeq.getAndIncrement()
                val locals = safeBuildLocals(methodSig, args, paramNames, methodKey)
                buffer.frames.add(
                    Frame(
                        id = frameId,
                        sourceFile = sourceFile,
                        line = line,
                        methodSig = methodSig,
                        locals = locals,
                    ),
                )
                if (methodKey != null) buffer.frameMethodKey[frameId] = methodKey
                val node = MutableNode(frameId, methodSig)
                val parent = buffer.stack.lastOrNull()
                if (parent == null) buffer.rootNodes.add(node) else parent.children.add(node)
                buffer.stack.addLast(node)
                buffer.depth++
                Token(key, frameId, node)
            }
        } catch (t: Throwable) {
            logCaptureFailure("enter", methodSig, t)
            null
        } finally {
            inRecorder.set(false)
        }
    }

    fun onExit(token: Token?, returnValue: Any?, thrown: Throwable?) {
        if (token == null) return
        if (inRecorder.get()) return
        inRecorder.set(true)
        try {
            val buffer = buffers[token.key] ?: return
            synchronized(buffer) {
                if (thrown == null) {
                    addReturn(buffer, token.frameId, returnValue)
                } else if (buffer.errorMessage == null) {
                    // record the first (innermost) throw as the failure point
                    buffer.errorMessage = thrown.message ?: thrown.javaClass.name
                    buffer.errorFrameId = token.frameId
                }

                // Pop our node if it's the top (defensive against reentrancy gaps).
                if (buffer.stack.lastOrNull() === token.node) {
                    buffer.stack.removeLast()
                } else {
                    buffer.stack.remove(token.node)
                }
                buffer.depth--

                if (buffer.depth <= 0) {
                    buffers.remove(token.key)
                    flush(buffer)
                }
            }
        } catch (t: Throwable) {
            // never propagate into instrumented code
        } finally {
            inRecorder.set(false)
        }
    }

    /** Generic I/O boundary snapshot (DB/Redis/HTTP). Best-effort; attached to the current request. */
    fun onIo(kind: IoKind, label: String, request: Any?, response: Any?) {
        if (inRecorder.get()) return
        inRecorder.set(true)
        try {
            val requestId = currentRequestId() ?: return
            val buffer = currentBuffer(requestId) ?: return
            synchronized(buffer) {
                val id = buffer.ioSeq.getAndIncrement()
                val event = IoEvent(
                    id = id,
                    kind = kind,
                    label = label,
                    request = serializer.serialize(request),
                    response = serializer.serialize(response),
                )
                buffer.io.add(event)
                // Link the I/O to the currently-executing frame, if any.
                val top = buffer.stack.lastOrNull()
                if (top != null) {
                    val idx = buffer.frames.indexOfFirst { it.id == top.entryFrameId }
                    if (idx >= 0 && buffer.frames[idx].ioRef == null) {
                        buffer.frames[idx] = buffer.frames[idx].copy(ioRef = id)
                    }
                }
            }
        } catch (t: Throwable) {
            // swallow
        } finally {
            inRecorder.set(false)
        }
    }

    /** Attach a business identifier to the current MDC requestId. Called by the public GhostRun API. */
    @JvmStatic
    fun addIdentifier(key: String, value: String?) {
        if (inRecorder.get()) return
        val normalizedKey = key.trim()
        val normalizedValue = value?.trim()
        if (!RequestMapping.isValidKey(normalizedKey) || normalizedValue.isNullOrBlank()) return
        inRecorder.set(true)
        try {
            val requestId = currentRequestId() ?: return
            val key = currentBufferKey(requestId)
            val buffer = buffers.computeIfAbsent(key) { Buffer(requestId) }
            synchronized(buffer) {
                buffer.identifiers.getOrPut(normalizedKey) { LinkedHashSet() }.add(normalizedValue)
            }
        } catch (t: Throwable) {
            // never propagate into application code
        } finally {
            inRecorder.set(false)
        }
    }

    /**
     * Basic-block coverage probe, inserted at every block leader by the [cfg.BlockProbeTransformer].
     * Attributes [blockIndex] to the CURRENT frame (top of this request's call stack) so flush can turn
     * coverage into BranchHits. Honors the re-entrancy guard: probes inside Recorder/serialization are
     * ignored (and probes outside any captured request are dropped). Never throws.
     */
    @JvmStatic
    fun block(methodKey: String, blockIndex: Int) {
        if (inRecorder.get()) return
        inRecorder.set(true)
        try {
            val requestId = currentRequestId() ?: return
            val buffer = currentBuffer(requestId) ?: return
            synchronized(buffer) {
                val top = buffer.stack.lastOrNull() ?: return
                // Defensive: only attribute to a frame whose methodKey matches this probe's method.
                // (Guards against a probe firing while a different method is on top, e.g. odd inlining.)
                val frameKey = buffer.frameMethodKey[top.entryFrameId]
                if (frameKey != null && frameKey != methodKey) return
                recordBranchPathEntry(buffer, top.entryFrameId, methodKey, blockIndex)
                recordBranchDecision(buffer, top.entryFrameId, methodKey, blockIndex)
                recordReturnLine(buffer, top.entryFrameId, methodKey, blockIndex)
            }
        } catch (t: Throwable) {
            // swallow
        } finally {
            inRecorder.set(false)
        }
    }

    private fun recordBranchDecision(buffer: Buffer, entryFrameId: Int, methodKey: String, blockIndex: Int) {
        val analysis = AnalysisRegistry.get(methodKey) ?: return
        val branchId = analysis.branchBlockIds[blockIndex] ?: return
        val ref = branchRefFor(analysis, branchId) ?: return
        val entryFrame = buffer.frames.firstOrNull { it.id == entryFrameId } ?: return
        val decisionFrameId = buffer.frameSeq.getAndIncrement()
        buffer.frames.add(
            Frame(
                id = decisionFrameId,
                sourceFile = ref.sourceFile,
                line = ref.line,
                methodSig = entryFrame.methodSig,
                locals = entryFrame.locals,
            ),
        )
        buffer.pendingBranches
            .getOrPut(entryFrameId) { ArrayDeque() }
            .addLast(PendingBranch(branchId = branchId, decisionFrameId = decisionFrameId, drivenBy = entryFrame.locals))
    }

    private fun recordBranchPathEntry(buffer: Buffer, entryFrameId: Int, methodKey: String, blockIndex: Int) {
        val analysis = AnalysisRegistry.get(methodKey) ?: return
        val refs = analysis.branchRefsByBlock[blockIndex].orEmpty()
        if (refs.isEmpty()) return
        val pending = buffer.pendingBranches[entryFrameId] ?: return
        val pendingIter = pending.iterator()
        while (pendingIter.hasNext()) {
            val decision = pendingIter.next()
            val takenRef = refs.firstOrNull { it.branchId == decision.branchId } ?: continue
            pendingIter.remove()

            val hitId = buffer.branchSeq.getAndIncrement()
            val hit = BranchHit(
                id = hitId,
                branchId = takenRef.branchId,
                sourceFile = takenRef.sourceFile,
                line = takenRef.line,
                conditionText = takenRef.conditionText,
                taken = takenRef.edgeLabel,
                drivenBy = decision.drivenBy,
            )
            buffer.branches.add(hit)
            attachBranchRef(buffer, entryFrameId, hitId)
            attachBranchRef(buffer, decision.decisionFrameId, hitId)

            val entryFrame = buffer.frames.firstOrNull { it.id == entryFrameId } ?: return
            val pathLine = analysis.blockStartLines[blockIndex]?.takeIf { it > 0 } ?: takenRef.line
            val pathFrameId = buffer.frameSeq.getAndIncrement()
            buffer.frames.add(
                Frame(
                    id = pathFrameId,
                    sourceFile = takenRef.sourceFile,
                    line = pathLine,
                    methodSig = entryFrame.methodSig,
                    locals = entryFrame.locals,
                    branchRef = hitId,
                ),
            )
            return
        }
    }

    private fun recordReturnLine(buffer: Buffer, entryFrameId: Int, methodKey: String, blockIndex: Int) {
        val analysis = AnalysisRegistry.get(methodKey) ?: return
        if (blockIndex !in analysis.returnBlocks) return
        if (entryFrameId in buffer.returnFrameByEntry) return
        val entryFrame = buffer.frames.firstOrNull { it.id == entryFrameId } ?: return
        val line = analysis.blockStartLines[blockIndex]?.takeIf { it > 0 } ?: analysis.firstLine
        val frameId = buffer.frameSeq.getAndIncrement()
        buffer.frames.add(
            Frame(
                id = frameId,
                sourceFile = analysis.sourceFile,
                line = line,
                methodSig = entryFrame.methodSig,
                locals = entryFrame.locals,
                branchRef = entryFrame.branchRef,
            ),
        )
        buffer.returnFrameByEntry[entryFrameId] = frameId
    }

    private fun branchRefFor(analysis: com.headout.ghostrun.agent.cfg.MethodAnalyzer.MethodAnalysis, branchId: String) =
        analysis.branchRefsByBlock.values.asSequence().flatten().firstOrNull { it.branchId == branchId }

    private fun attachBranchRef(buffer: Buffer, frameId: Int, branchId: Int) {
        val idx = buffer.frames.indexOfFirst { it.id == frameId }
        if (idx < 0) return
        val frame = buffer.frames[idx]
        buffer.frames[idx] = frame.copy(branchRef = frame.branchRef ?: branchId)
    }

    // ---- assembly --------------------------------------------------------------------------------

    private fun flush(buffer: Buffer) {
        try {
            val outcome: Outcome = if (buffer.errorMessage != null) {
                Outcome.Error(buffer.errorMessage!!, buffer.errorFrameId.coerceAtLeast(0))
            } else {
                Outcome.Success
            }

            // 1) Fix method-entry frame coordinates (real sourceFile/line). Branch/path frames already
            // carry their exact runtime source line because block probes emitted them immediately.
            val frames = buffer.frames.toMutableList()
            for (i in frames.indices) {
                val frame = frames[i]
                val methodKey = buffer.frameMethodKey[frame.id] ?: continue
                val analysis = AnalysisRegistry.get(methodKey) ?: continue

                // Replace the <SimpleName>.kt / line-0 placeholders with the analyzer's real coordinates.
                if (frame.line <= 0) {
                    frames[i] = frame.copy(sourceFile = analysis.sourceFile, line = analysis.firstLine)
                }
            }

            val trace = Trace(
                requestId = buffer.requestId,
                repo = config.repo,
                sourceCommitSha = config.sha,
                startedAt = buffer.startedAt,
                outcome = outcome,
                frames = frames.toList(),
                callTree = buffer.rootNodes.map { it.freeze() },
                branches = buffer.branches.toList(),
                io = buffer.io.toList(),
                cfg = cfgSliceFor(buffer.branches),
            )
            sink.flush(trace)
            flushMapping(buffer)

            if (System.getProperty("ghostrun.debug") == "true") {
                System.err.println(
                    "[ghostrun] flush ${buffer.requestId}: frames=${frames.size} branches=${buffer.branches.size}",
                )
            }
        } catch (t: Throwable) {
            System.err.println("[ghostrun] failed to assemble trace for ${buffer.requestId}: ${t.message}")
        }
    }

    private fun cfgSliceFor(branches: List<BranchHit>): CfgBundle? {
        if (branches.isEmpty() || AnalysisRegistry.isEmpty()) return null
        return try {
            AnalysisRegistry
                .buildBundle(config.repo, config.sha)
                .sliceFor(branches.mapTo(LinkedHashSet()) { it.branchId })
                .also { lastBundle = it }
        } catch (t: Throwable) {
            null
        }
    }

    private fun flushMapping(buffer: Buffer) {
        val identifiers = buffer.identifiers
            .mapValues { (_, values) -> values.toList() }
            .filterValues { it.isNotEmpty() }
        if (identifiers.isEmpty()) return

        sink.flushMapping(
            RequestMapping(
                requestId = buffer.requestId,
                repo = config.repo,
                sourceCommitSha = config.sha,
                startedAt = buffer.startedAt,
                updatedAt = System.currentTimeMillis(),
                identifiers = identifiers,
            ),
        )
    }

    private fun buildLocals(args: Array<Any?>?, paramNames: Array<String>?, methodKey: String?): Map<String, JsonValue> {
        if (args == null || args.isEmpty()) return emptyMap()
        val analyzedNames = methodKey?.let { AnalysisRegistry.get(it)?.paramNames }
        val out = LinkedHashMap<String, JsonValue>(args.size)
        for (i in args.indices) {
            val name = paramNames?.getOrNull(i)?.takeIf { isUsefulParamName(it) }
                ?: analyzedNames?.getOrNull(i)?.takeIf { isUsefulParamName(it) }
                ?: inferArgName(args[i], i)
            val encoded = serializer.serialize(args[i])
            out[name] = encoded
        }
        return out
    }

    private fun safeBuildLocals(
        methodSig: String,
        args: Array<Any?>?,
        paramNames: Array<String>?,
        methodKey: String?,
    ): Map<String, JsonValue> =
        try {
            buildLocals(args, paramNames, methodKey)
        } catch (t: Throwable) {
            logCaptureFailure("locals", methodSig, t)
            mapOf("_captureError" to JsonPrimitive("${t.javaClass.simpleName}: ${t.message}"))
        }

    private fun addReturn(buffer: Buffer, frameId: Int, returnValue: Any?) {
        // Skip Unit/void-ish returns to keep frames clean.
        if (returnValue == null || returnValue is Unit) return
        val encoded = try {
            serializer.serialize(returnValue)
        } catch (t: Throwable) {
            JsonPrimitive("<unserializable return: ${t.javaClass.simpleName}: ${t.message}>")
        }
        val targetFrameId = buffer.returnFrameByEntry[frameId] ?: frameId
        val idx = buffer.frames.indexOfFirst { it.id == targetFrameId }
        if (idx < 0) return
        val frame = buffer.frames[idx]
        val merged = LinkedHashMap(frame.locals)
        merged["return"] = encoded
        buffer.frames[idx] = frame.copy(locals = merged)
    }

    private fun isUsefulParamName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.matches(Regex("arg\\d+"))) return false
        return true
    }

    private fun inferArgName(value: Any?, index: Int): String {
        if (value == null) return "value${index + 1}"
        val simple = value.javaClass.simpleName
            .substringBefore('$')
            .takeIf { it.isNotBlank() }
            ?: return "value${index + 1}"
        val base = simple.replaceFirstChar { it.lowercaseChar() }
        return when {
            base == "string" || base.endsWith("String") -> "value${index + 1}"
            base == "integer" || base == "int" || base == "long" || base == "double" || base == "boolean" ->
                "value${index + 1}"
            else -> base
        }
    }

    // ---- MDC correlation -------------------------------------------------------------------------

    private fun currentRequestId(): String? {
        val getter = resolveMdcGet() ?: return null
        return try {
            getter.invoke(null, config.mdcKey) as? String
        } catch (t: Throwable) {
            null
        }
    }

    private fun currentBufferKey(requestId: String): BufferKey =
        BufferKey(requestId = requestId, threadId = Thread.currentThread().id)

    private fun currentBuffer(requestId: String): Buffer? =
        buffers[currentBufferKey(requestId)]

    private fun logCaptureFailure(stage: String, methodSig: String?, t: Throwable) {
        val debug = System.getProperty("ghostrun.debug") == "true"
        val important = methodSig?.contains("PaymentService") == true
        if (!debug && !important) return
        System.err.println("[ghostrun] method $stage capture failed for $methodSig: ${t.javaClass.name}: ${t.message}")
        if (debug) t.printStackTrace()
    }

    private fun resolveMdcGet(): Method? {
        if (mdcResolved) return mdcGet
        synchronized(this) {
            if (mdcResolved) return mdcGet
            mdcGet = try {
                Class.forName("org.slf4j.MDC").getMethod("get", String::class.java)
            } catch (t: Throwable) {
                null // slf4j absent -> no correlation -> capture disabled
            }
            mdcResolved = true
            return mdcGet
        }
    }
}
