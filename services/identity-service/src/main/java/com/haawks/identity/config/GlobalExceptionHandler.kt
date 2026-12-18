package com.haawks.identity.config

import com.haawks.identity.service.RateLimitedException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/**
 * Maps auth/domain exceptions to clean Sprint-2 error states.
 *
 * Lives in com.haawks.identity.config so it is picked up by IdentityApplication's
 * component scan (root com.haawks.identity). Without a registered advice, domain
 * exceptions bubble up through the Spring Security filter chain and surface as a
 * bare 403 with no body, so the client cannot distinguish "suspended account" from
 * "bad password".
 */
@RestControllerAdvice
class GlobalExceptionHandler {

    private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    @ExceptionHandler(RateLimitedException::class)
    fun rateLimited(ex: RateLimitedException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .body(mapOf("error" to "RATE_LIMITED", "message" to (ex.message ?: "Rate limited")))
    }

    // Invalid credentials, firm already exists, invalid/expired/revoked refresh token,
    // unknown user, bad OTP, etc.
    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(ex: IllegalArgumentException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(mapOf("error" to "BAD_REQUEST", "message" to (ex.message ?: "Bad request")))
    }

    // Account suspended, no role assigned — a legitimate-authz failure.
    @ExceptionHandler(IllegalStateException::class)
    fun conflict(ex: IllegalStateException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(mapOf("error" to "CONFLICT", "message" to (ex.message ?: "Conflict")))
    }

    // Malformed request bodies (bad JSON, wrong types like "abc" for an int
    // field, missing required fields) are CLIENT errors, not 500s. Covers
    // HttpMessageNotReadableException (Spring 7: subclass of
    // HttpMessageConversionException). Never log the raw body — it may carry
    // secrets or PII.
    @ExceptionHandler(org.springframework.http.converter.HttpMessageConversionException::class)
    fun malformedBody(ex: org.springframework.http.converter.HttpMessageConversionException): ResponseEntity<Map<String, String>> {
        log.warn("Malformed request body: ${ex.message}")
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(mapOf("error" to "BAD_REQUEST", "message" to "Malformed request body"))
    }

    @ExceptionHandler(Exception::class)
    fun unexpected(ex: Exception): ResponseEntity<Map<String, String>> {
        log.error("Unhandled exception during request", ex)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(mapOf("error" to "INTERNAL", "message" to "An unexpected error occurred"))
    }
}
