package com.headout.ghostrun.store

import com.headout.ghostrun.trace.Outcome

/**
 * Dev CLI: load a trace by requestId and print a summary. Reusable for verifying captures (agent or
 * seed) landed in Mongo. Run via `./gradlew :core:loadTrace -Prequestid=<id>` (or env GHOSTRUN_TRACE_ID).
 */
fun main(args: Array<String>) {
    val requestId = args.firstOrNull() ?: System.getenv("GHOSTRUN_TRACE_ID")
        ?: error("usage: pass a requestId as the first arg or set GHOSTRUN_TRACE_ID")

    TraceStore().use { store ->
        val trace = store.load(requestId)
        if (trace == null) {
            println("✗ no trace found for requestId=$requestId")
            return
        }
        val outcome = when (val o = trace.outcome) {
            is Outcome.Success -> "SUCCESS"
            is Outcome.Error -> "ERROR(${o.message})"
        }
        println("✓ loaded $requestId  repo=${trace.repo}@${trace.sourceCommitSha.take(8)}  $outcome")
        println("  frames=${trace.frames.size}  branches=${trace.branches.size}  io=${trace.io.size}  callTree=${trace.callTree.size}")
        trace.frames.take(8).forEach { println("    frame ${it.id}: ${it.sourceFile}:${it.line} ${it.methodSig}  locals=${it.locals.keys}") }
        if (trace.branches.isNotEmpty()) {
            println("  branch decisions:")
            trace.branches.take(10).forEach { println("    ${it.branchId}  ${it.conditionText} => ${it.taken}") }
        }
    }
}
