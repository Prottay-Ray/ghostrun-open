package com.headout.ghostrun.web

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReplayServerTest {

    @Test
    fun `index page serves`() = testApplication {
        application { ghostrunModule() }
        val response = client.get("/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("GhostRun"))
    }

    @Test
    fun `replay page serves and embeds the jetbrains deep link`() = testApplication {
        application { ghostrunModule() }
        val response = client.get("/replay/ghostrun-demo-checkout-success")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("idea://ghostrun-replay?requestId=ghostrun-demo-checkout-success"),
            "landing page must deep-link into the IDE via the registered product scheme")
        assertTrue(body.contains("jetbrains://idea/ghostrun-replay?requestId=ghostrun-demo-checkout-success"),
            "must also offer the JetBrains Toolbox form")
        assertTrue(body.contains("Open in IntelliJ"))
        assertTrue(body.contains("fallback"), "must include a graceful fallback section")
    }

    @Test
    fun `default deep link uses the product scheme and url-encodes the requestId`() {
        assertEquals("idea://ghostrun-replay?requestId=a%2Fb%20c", deepLink("a/b c"))
    }

    @Test
    fun `toolbox link uses the jetbrains scheme`() {
        assertEquals("jetbrains://idea/ghostrun-replay?requestId=demo", toolboxLink("demo"))
    }
}
