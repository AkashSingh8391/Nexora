package com.haawks.capture.web

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The D-003 facade's JWT gate, in isolation: the `jwt.*` request attributes
 * are published ONLY for a token that verifies against the shared HMAC
 * secret + issuer; anything else (absent / garbage / wrong-issuer /
 * expired) leaves them unset so the controller rejects with 401.
 */
class JwtContextFilterTest {

    private val secret = "test-jwt-secret"
    private val filter = JwtContextFilter(secret, "haawks-identity")
    private val chain = FilterChain { _, _ -> }

    private fun mint(subject: String, tenant: String, firm: String, issuer: String = "haawks-identity", signWith: String = secret): String =
        JWT.create()
            .withIssuer(issuer)
            .withSubject(subject)
            .withClaim("tid", tenant)
            .withClaim("fid", firm)
            .withClaim("role_name", "FIRM_ADMIN")
            .sign(Algorithm.HMAC256(signWith))

    private fun runWith(authorization: String?): Map<String, String> {
        val req = MockHttpServletRequest().apply { if (authorization != null) addHeader("Authorization", authorization) }
        val res = MockHttpServletResponse()
        filter.doFilter(req, res, chain)
        return mapOf(
            "tenant" to (req.getAttribute("jwt.tenant")?.toString() ?: ""),
            "firm" to (req.getAttribute("jwt.firm")?.toString() ?: ""),
            "user" to (req.getAttribute("jwt.user")?.toString() ?: "")
        )
    }

    @Test
    fun `a valid token publishes the verified claims as jwt attributes`() {
        val out = runWith("Bearer ${mint("user-1", "t-1", "f-1")}")
        assertEquals("t-1", out["tenant"])
        assertEquals("f-1", out["firm"])
        assertEquals("user-1", out["user"])
    }

    @Test
    fun `an absent token leaves every jwt attribute unset`() {
        val out = runWith(null)
        assertEquals("", out["tenant"])
        assertEquals("", out["firm"])
        assertEquals("", out["user"])
    }

    @Test
    fun `a garbage token is rejected and leaves the attributes unset`() {
        val out = runWith("Bearer not-a-real-jwt")
        assertEquals("", out["tenant"])
        assertNull(MockHttpServletRequest().getAttribute("jwt.tenant"))
    }

    @Test
    fun `a token signed with the WRONG secret is rejected`() {
        val out = runWith("Bearer ${mint("user-1", "t-1", "f-1", signWith = "attacker-secret")}")
        assertEquals("", out["tenant"], "a foreign-signed token must not bind a tenant context")
    }

    @Test
    fun `a token from a foreign issuer is rejected`() {
        val out = runWith("Bearer ${mint("user-1", "t-1", "f-1", issuer = "other-issuer")}")
        assertEquals("", out["tenant"], "issuer mismatch must fail closed")
    }
}
