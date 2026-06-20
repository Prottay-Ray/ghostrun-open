package com.headout.ghostrun.plugin.data

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceVersionGuardTest {

    @Test
    fun `identical shas are equivalent`() {
        assertTrue(SourceVersionGuard.shaEquivalent("62efcf97f1c906b07b806415310bf9c3d8351516", "62efcf97f1c906b07b806415310bf9c3d8351516"))
    }

    @Test
    fun `full sha matches its abbreviated form`() {
        assertTrue(SourceVersionGuard.shaEquivalent("62efcf97f1c906b07b806415310bf9c3d8351516", "62efcf97"))
        assertTrue(SourceVersionGuard.shaEquivalent("62efcf97", "62efcf97f1c906b07b806415310bf9c3d8351516"))
    }

    @Test
    fun `different shas are not equivalent`() {
        assertFalse(SourceVersionGuard.shaEquivalent("62efcf97f1c9", "8205a5499752"))
    }

    @Test
    fun `differing shas with a short shared prefix do not match`() {
        // Below the 7-char prefix floor, only exact equality counts (these differ at char 6).
        assertFalse(SourceVersionGuard.shaEquivalent("62efc1", "62efc2"))
    }
}
