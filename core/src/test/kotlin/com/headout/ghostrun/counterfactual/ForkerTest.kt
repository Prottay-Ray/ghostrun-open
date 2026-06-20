package com.headout.ghostrun.counterfactual

import com.headout.ghostrun.seed.DemoCfg
import com.headout.ghostrun.seed.DemoPredicateRules
import com.headout.ghostrun.seed.DemoScenario.Branches
import com.headout.ghostrun.seed.SeedCheckoutTrace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ForkerTest {

    private val forker = Forker(DemoCfg.bundle(), SeedCheckoutTrace.success(), DemoPredicateRules)

    private fun ForkedPath.step(branchId: String) = steps.first { it.branchId == branchId }

    @Test
    fun `cardCountry UK to FR flips EEA and makes 3DS mandatory`() {
        val path = forker.fork(ForkOverride.CardCountry("FR"))

        val eea = path.step(Branches.EEA)
        assertEquals(ForkStatus.CHANGED, eea.status)
        assertEquals("FALSE", eea.original)
        assertEquals("TRUE", eea.forked)

        val threeDs = path.step(Branches.THREE_DS)
        assertEquals(ForkStatus.CHANGED, threeDs.status)
        assertEquals("PREFER_NO", threeDs.original)
        assertEquals("PREFER_YES", threeDs.forked, "FR is in EEA → 3DS becomes mandatory")

        assertEquals(Branches.EEA, path.divergenceBranchId, "EEA is the first changed decision")
    }

    @Test
    fun `cardCountry fork honestly marks opaque branches UNKNOWN, leaves untouched ones UNCHANGED`() {
        val path = forker.fork(ForkOverride.CardCountry("FR"))

        // PG routing + Riskified classification depend on cardCountry but have no rule → UNKNOWN.
        assertEquals(ForkStatus.UNKNOWN, path.step(Branches.PG_ROUTING).status)
        assertEquals(ForkStatus.UNKNOWN, path.step(Branches.RISKIFIED_CLASSIFY).status)
        assertNull(path.step(Branches.PG_ROUTING).forked)

        // Session-vs-direct doesn't depend on cardCountry → held UNCHANGED.
        assertEquals(ForkStatus.UNCHANGED, path.step(Branches.SESSION_VS_DIRECT).status)
    }

    @Test
    fun `amount to 0 makes Riskified ineligible`() {
        val path = forker.fork(ForkOverride.Amount(0.0))
        val amount = path.step(Branches.RISKIFIED_AMOUNT)
        assertEquals(ForkStatus.CHANGED, amount.status)
        assertEquals("FALSE", amount.original)
        assertEquals("TRUE", amount.forked, "amount <= 0 → Riskified ineligible")
        // Amount doesn't touch the EEA/3DS inputs → those stay put.
        assertEquals(ForkStatus.UNCHANGED, path.step(Branches.EEA).status)
    }

    @Test
    fun `disabling RISKIFIED_SHADOW_MODE_CALL flips the shadow decision`() {
        val path = forker.fork(ForkOverride.FeatureFlag("RISKIFIED_SHADOW_MODE_CALL", enabled = false))
        val shadow = path.step(Branches.RISKIFIED_SHADOW_FLAG)
        assertEquals(ForkStatus.CHANGED, shadow.status)
        assertEquals("TRUE", shadow.original)
        assertEquals("FALSE", shadow.forked)
    }

    @Test
    fun `direct branch override flips exactly that decision`() {
        val path = forker.fork(ForkOverride.BranchDecision(Branches.FRAUD_BLOCK, "TRUE"))
        val block = path.step(Branches.FRAUD_BLOCK)
        assertEquals(ForkStatus.CHANGED, block.status)
        assertEquals("TRUE", block.forked)
        assertEquals(Branches.FRAUD_BLOCK, path.divergenceBranchId)
    }

    @Test
    fun `the fork is honest about undetermined branches (unknown beyond here)`() {
        val path = forker.fork(ForkOverride.CardCountry("FR"))
        // Every UNKNOWN step must refuse to guess a decision...
        path.steps.filter { it.status == ForkStatus.UNKNOWN }.forEach { assertNull(it.forked) }
        // ...and the summary must call out that some branches are undetermined.
        assertTrue(path.summary.contains("undetermined"), "summary should disclose undetermined branches: ${path.summary}")
    }

    @Test
    fun `no-op override changes nothing`() {
        val path = forker.fork(ForkOverride.CardCountry("GB")) // already GB
        assertNull(path.divergenceBranchId)
        assertTrue(path.steps.none { it.status == ForkStatus.CHANGED })
        // EEA recomputes to the same FALSE → UNCHANGED, not CHANGED.
        assertEquals(ForkStatus.UNCHANGED, path.step(Branches.EEA).status)
        assertNotNull(path.summary)
    }
}
