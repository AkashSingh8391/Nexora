package com.nexora.connector.saas

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import java.net.URI
import java.net.http.HttpRequest
import java.util.Base64

class ProviderOAuthTest {
    private val env = MockEnvironment().withProperty("CONNECTOR_CREDENTIAL_KEY", Base64.getEncoder().encodeToString(ByteArray(32)))
    private val owner = listOf("tenant", "firm", "admin")
    private val mapper = jacksonObjectMapper()
    private var calls = 0
    private val service = object : ProviderOAuth(env) {
        override fun request(builder: HttpRequest.Builder): com.fasterxml.jackson.databind.JsonNode {
            calls++
            val uri = builder.build().uri()
            if (uri.path == "/connections") return mapper.readTree("""[{"tenantId":"org"}]""")
            return mapper.readTree("""{"access_token":"sample-$calls","refresh_token":"refresh-$calls","expires_in":30}""")
        }
    }

    private fun start(type: String): String {
        env.setProperty("CONNECTOR_" + type.uppercase() + "_CLIENT_ID", "sample-app")
        env.setProperty("CONNECTOR_" + type.uppercase() + "_CLIENT_SECRET", "test-secret")
        val url = URI.create(service.start(type,owner))
        assertEquals("https",url.scheme)
        assertFalse(url.toString().contains("test-secret"))
        assertTrue(url.query.contains("redirect_uri=http://localhost:5173/connections"))
        if (type != "xero") assertTrue(url.query.contains("code_challenge_method=S256"))
        return url.query.substringAfter("state=").substringBefore("&")
    }

    @Test
    fun exchangesAndRefreshes() {
        for (type in listOf("microsoft365","googledrive","dropbox","xero")) {
            val state = start(type)
            val (provider, raw) = service.finish(owner,state,"test-code")
            assertEquals(type,provider)
            val first = ProviderToken.parse(raw)!!
            val second = ProviderToken.parse(service.refresh(type,raw))!!
            assertNotEquals(first.accessToken,second.accessToken)
            assertNotEquals(first.refreshToken,second.refreshToken)
            if (type == "xero") assertEquals("org",second.providerTenant)
            assertThrows(IllegalArgumentException::class.java) { service.finish(owner,state,"replay") }
        }
    }

    @Test
    fun deniesWrongAccountAndMissingConfiguration() {
        assertThrows(IllegalStateException::class.java) { service.start("microsoft365",owner) }
        val state = start("microsoft365")
        assertThrows(IllegalArgumentException::class.java) { service.finish(listOf("other"),state,"code") }
        assertEquals(0,calls)
    }
    @Test
    fun expiredConsentRequiresReconnectAndValidTokensSkipRefresh() {
        for (type in listOf("googledrive", "dropbox", "xero", "microsoft365")) {
            val state = start(type)
            val (_, raw) = service.finish(owner, state, "test")
            val saved = mapper.readTree(raw) as com.fasterxml.jackson.databind.node.ObjectNode
            val before = calls
            val valid = saved.put("expiresAt", java.time.Instant.now().epochSecond + 3600).toString()
            assertEquals(valid, service.refresh(type, valid))
            saved.put("expiresAt", 1L)
            val rotated = service.refresh(type, saved.toString())
            assertNotEquals(saved.path("accessToken").asText(), ProviderToken.parse(rotated)!!.accessToken)
            assertEquals(before + 1, calls)
            saved.remove("refreshToken")
            val error = assertThrows(IllegalStateException::class.java) { service.refresh(type, saved.toString()) }
            assertTrue(error.message.orEmpty().contains("Reconnect"))
            assertEquals(before + 1, calls)
        }
    }
}
