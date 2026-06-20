package com.headout.ghostrun.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentConfigTest {

    @Test
    fun `broad root package matches modules under the same codebase`() {
        val config = AgentConfig.parse(
            "packages=com.wallstreet;mdcKey=requestId;repo=wall-street;sha=abc123",
        )

        assertEquals(listOf("com.wallstreet"), config.packages)
        assertTrue(config.matchesPackage("com.wallstreet.payment.service.PaymentService"))
        assertTrue(config.matchesPackage("com.wallstreet.fraud.service.FraudFacade"))
        assertTrue(config.matchesPackage("com.wallstreet.checkout.new.service.gateways.EUCheckoutPaymentGateway"))
        assertFalse(config.matchesPackage("tourlandish.common.enums.payment.PaymentGateway"))
    }

    @Test
    fun `packages supports comma and pipe separated prefixes`() {
        val comma = AgentConfig.parse("packages=com.wallstreet,tourlandish;mdcKey=requestId")
        val pipe = AgentConfig.parse("packages=com.wallstreet|tourlandish;mdcKey=requestId")

        assertEquals(listOf("com.wallstreet", "tourlandish"), comma.packages)
        assertEquals(comma.packages, pipe.packages)
        assertTrue(comma.matchesPackage("com.wallstreet.payment.service.PaymentService"))
        assertTrue(comma.matchesPackage("tourlandish.common.enums.payment.PaymentGateway"))
    }

    @Test
    fun `comma can still separate top level assignments`() {
        val config = AgentConfig.parse("packages=com.wallstreet,mdcKey=traceId,repo=wall-street,sha=abc123")

        assertEquals(listOf("com.wallstreet"), config.packages)
        assertEquals("traceId", config.mdcKey)
        assertEquals("wall-street", config.repo)
        assertEquals("abc123", config.sha)
    }

    @Test
    fun `exclude packages denylist value carrier roots inside broad packages`() {
        val config = AgentConfig.parse(
            "packages=com.wallstreet,tourlandish;" +
                "excludePackages=com.wallstreet.common.model,com.wallstreet.common.enums,tourlandish.common.enums",
        )

        assertEquals(
            listOf("com.wallstreet.common.model", "com.wallstreet.common.enums", "tourlandish.common.enums"),
            config.excludePackages,
        )
        assertTrue(config.matchesPackage("com.wallstreet.payment.service.PaymentService"))
        assertFalse(config.matchesPackage("com.wallstreet.common.model.PaymentInitiationRequest"))
        assertFalse(config.matchesPackage("com.wallstreet.common.enums.Feature"))
        assertFalse(config.matchesPackage("tourlandish.common.enums.payment.PaymentGateway"))
    }
}
