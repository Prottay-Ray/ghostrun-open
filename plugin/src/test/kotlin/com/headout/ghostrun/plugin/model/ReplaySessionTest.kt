package com.headout.ghostrun.plugin.model

import com.headout.ghostrun.seed.DemoCfg
import com.headout.ghostrun.seed.DemoScenario
import com.headout.ghostrun.seed.SeedCheckoutTrace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReplaySessionTest {

    private fun session() = ReplaySession(SeedCheckoutTrace.success(), DemoCfg.bundle())

    @Test
    fun `starts at frame 0`() {
        val s = session()
        assertEquals(0, s.currentIndex)
        assertTrue(s.isAtStart)
        assertFalse(s.isAtEnd)
    }

    @Test
    fun `steps forward and backward symmetrically`() {
        val s = session()
        assertTrue(s.stepForward())
        assertEquals(1, s.currentIndex)
        assertTrue(s.stepBack())
        assertEquals(0, s.currentIndex)
    }

    @Test
    fun `cannot step before start or past end`() {
        val s = session()
        assertFalse(s.stepBack(), "stepping back at frame 0 must be a no-op")
        s.jumpTo(s.frameCount - 1)
        assertTrue(s.isAtEnd)
        assertFalse(s.stepForward(), "stepping forward at the last frame must be a no-op")
    }

    @Test
    fun `listener fires on frame change`() {
        val s = session()
        var fired = 0
        s.addListener { fired++ }
        s.stepForward()
        s.stepForward()
        s.stepBack()
        assertEquals(3, fired)
    }

    @Test
    fun `jumpToFrameId moves to the frame with that id`() {
        val s = session()
        s.jumpToFrameId(13) // EEA frame
        assertEquals(13, s.currentFrame.id)
        assertEquals(790, s.currentFrame.line)
    }

    @Test
    fun `edgesFor marks exactly the taken edge and keeps untaken edges`() {
        val s = session()
        val eea = s.trace.branches.first { it.branchId == DemoScenario.Branches.EEA }
        val edges = s.edgesFor(eea)
        assertTrue(edges.size >= 2, "untaken edges must be present")
        assertEquals(1, edges.count { it.taken }, "exactly one edge is taken")
        assertEquals(eea.taken, edges.first { it.taken }.label)
    }

    @Test
    fun `io and branch resolve for the frames that reference them`() {
        val s = session()
        s.jumpToFrameId(1) // BIN lookup frame
        assertNotNull(s.ioForCurrentFrame(), "frame 1 references the BIN-lookup IoEvent")
        s.jumpToFrameId(13)
        assertNotNull(s.branchForCurrentFrame(), "frame 13 references the EEA BranchHit")
    }
}
