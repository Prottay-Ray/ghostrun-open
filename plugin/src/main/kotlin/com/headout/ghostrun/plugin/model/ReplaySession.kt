package com.headout.ghostrun.plugin.model

import com.headout.ghostrun.cfg.CfgBundle
import com.headout.ghostrun.cfg.CfgNode
import com.headout.ghostrun.trace.BranchHit
import com.headout.ghostrun.trace.Frame
import com.headout.ghostrun.trace.IoEvent
import com.headout.ghostrun.trace.Trace

/**
 * Pure replay model: a loaded [Trace] (+ optional [CfgBundle]) and a cursor over its frames, with
 * forward/back/jump navigation. Deliberately free of any IntelliJ dependency so the timeline logic
 * and trace→view mapping are unit-testable without the platform.
 */
class ReplaySession(
    val trace: Trace,
    val cfg: CfgBundle? = null,
) {
    fun interface Listener {
        fun onFrameChanged(session: ReplaySession)
    }

    private val listeners = mutableListOf<Listener>()

    var currentIndex: Int = 0
        private set

    val frameCount: Int get() = trace.frames.size
    val currentFrame: Frame get() = trace.frames[currentIndex]
    val isAtStart: Boolean get() = currentIndex == 0
    val isAtEnd: Boolean get() = currentIndex == frameCount - 1

    private val ioById: Map<Int, IoEvent> = trace.io.associateBy { it.id }
    private val branchById: Map<Int, BranchHit> = trace.branches.associateBy { it.id }

    fun addListener(listener: Listener) { listeners += listener }

    fun stepForward(): Boolean = if (!isAtEnd) { setIndex(currentIndex + 1); true } else false

    fun stepBack(): Boolean = if (!isAtStart) { setIndex(currentIndex - 1); true } else false

    fun jumpTo(index: Int) {
        require(index in 0 until frameCount) { "frame index $index out of range 0..${frameCount - 1}" }
        setIndex(index)
    }

    /** Jump to the first frame whose id matches [frameId] (used by the call-stack panel). */
    fun jumpToFrameId(frameId: Int) {
        trace.frames.indexOfFirst { it.id == frameId }.takeIf { it >= 0 }?.let { setIndex(it) }
    }

    private fun setIndex(index: Int) {
        if (index == currentIndex) return
        currentIndex = index
        listeners.forEach { it.onFrameChanged(this) }
    }

    // ---- trace → view helpers ----------------------------------------------

    fun ioForCurrentFrame(): IoEvent? = currentFrame.ioRef?.let { ioById[it] }

    fun branchForCurrentFrame(): BranchHit? = currentFrame.branchRef?.let { branchById[it] }

    fun cfgNodeFor(hit: BranchHit): CfgNode? = cfg?.nodeByBranchId(hit.branchId)

    /**
     * The edges of a branch's CFG node, each tagged as taken/untaken by matching the edge label to
     * [BranchHit.taken]. Empty if there's no CFG. Drives the branch panel's green/grey coloring.
     */
    fun edgesFor(hit: BranchHit): List<BranchEdgeView> =
        cfgNodeFor(hit)?.outgoing?.map { BranchEdgeView(it.label, it.to, taken = it.label == hit.taken) } ?: emptyList()
}

data class BranchEdgeView(
    val label: String,
    val toNodeId: String,
    val taken: Boolean,
)
