package com.headout.ghostrun.api

import com.headout.ghostrun.agent.Recorder

/**
 * Tiny application-facing API.
 *
 * Application code can call:
 *   GhostRun.add("bookingId", bookingId)
 *
 * The agent reads the active requestId from MDC and persists these mappings when the request trace
 * flushes. Calls are no-ops when the agent/MDC is not active.
 */
object GhostRun {
    @JvmStatic
    fun add(key: String, value: String?) {
        Recorder.addIdentifier(key, value)
    }
}
