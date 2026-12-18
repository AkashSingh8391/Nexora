package com.haawks.core.exception

import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.HttpRequestMethodNotSupportedException
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The catch-all 500 ("An unexpected error occurred") must not swallow
 * transient database outages — an unreachable shared DB or an exhausted pool
 * is retryable, and the client deserves a truthful 503. Regression test for
 * the 2026-12-01 share-link revoke outage (Hikari "Connection is not
 * available" → CannotCreateTransactionException → generic 500).
 */
class CoreExceptionHandlerTest {

    private val handler = CoreExceptionHandler()

    @Test
    fun `cannot open a JDBC connection is a 503, not the catch-all 500`() {
        val ex = CannotGetJdbcConnectionException("Unable to acquire JDBC Connection",
            SQLException("The connection attempt failed."))

        val resp = handler.cannotGetConnection(ex, null)

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.statusCode)
        val body = resp.body!!
        assertEquals("SERVICE_UNAVAILABLE", body["error"])
        assertTrue(body["message"]!!.contains("temporarily unavailable"))
    }

    @Test
    fun `cannot create a transaction is a 503 with a retry message`() {
        val ex = CannotCreateTransactionException("Could not open JPA EntityManager for transaction")

        val resp = handler.cannotStartTransaction(ex, null)

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.statusCode)
        assertEquals("SERVICE_UNAVAILABLE", resp.body!!["error"])
        assertTrue(resp.body!!["message"]!!.contains("try again"))
    }

    @Test
    fun `query timeout is a 503 like the other transient types`() {
        val ex = org.springframework.dao.QueryTimeoutException("statement timed out")

        val resp = handler.queryTimeout(ex, null)

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.statusCode)
    }

    @Test
    fun `a real constraint violation is NOT masked as a service outage`() {
        // Only the transient types map to 503; everything else (FK violations,
        // bad SQL, …) must still reach the catch-all 500 so real bugs surface.
        val ex = org.springframework.dao.DataIntegrityViolationException(
            "could not execute statement",
            SQLException("violates foreign key constraint")
        )
        val resp = handler.unexpected(ex, null)

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, resp.statusCode)
        assertEquals("An unexpected error occurred", resp.body!!["message"])
    }

    @Test
    fun `unsupported method returns 405 with supported methods`() {
        val exception = HttpRequestMethodNotSupportedException("POST", setOf("PATCH"))

        val response = handler.methodNotAllowed(exception)

        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.statusCode)
        assertTrue(response.headers.allow.contains(HttpMethod.PATCH))
        assertEquals("METHOD_NOT_ALLOWED", response.body?.get("error"))
        assertEquals(
            "HTTP method POST is not supported for this endpoint. Supported methods: PATCH.",
            response.body?.get("message")
        )
    }
}
