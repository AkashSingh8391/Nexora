package com.haawks.connector.web

import com.haawks.connector.registry.ConnectorRegistry.UnknownSourceException
import com.haawks.connector.storage.StorageException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.multipart.MaxUploadSizeExceededException

/**
 * Maps the facade's domain exceptions onto honest HTTP codes so staff UIs
 * get 4xx (their fault / not permitted), never a bare 500 for a domain
 * rejection (mirrors capture-service's [com.haawks.capture.web.
 * ReviewApiExceptionHandler]):
 *
 *  - missing verified JWT context        → 401 (no authenticated tenant/firm)
 *  - a malformed UUID in a path/body    → 400
 *  - an unknown source type             → 404 (there is nothing to act on)
 *  - a no-connection / bad-destination  → 400 (the service's require(...)
 *    guard: client file not live, source not connected, etc.)
 *  - a too-large upload                 → 413 (the size gate's own rule,
 *    §6.8 "throttle + bounded")
 *  - a state conflict (e.g. a run already terminal, reconnecting a
 *    DISCONNECTED connection mid-drive) → 409
 *  - an unconfigured storage host       → 503 (a deployment misconfiguration,
 *    not a caller fault — the item is re-queueable)
 *
 * Uncaught exceptions still surface as 500 (a real fault, logged).
 */
class ConnectorAccessDenied(message: String) : RuntimeException(message)

@RestControllerAdvice
class ConnectorApiExceptionHandler {
    @ExceptionHandler(ConnectorAccessDenied::class)
    fun forbidden(e: ConnectorAccessDenied) =
        ResponseEntity.status(HttpStatus.FORBIDDEN).body(body("FORBIDDEN", e.message ?: "Forbidden"))


    private val log = LoggerFactory.getLogger(javaClass)

    private fun body(code: String, message: String) = mapOf("error" to code, "message" to message)

    @ExceptionHandler(UnknownSourceException::class)
    fun unknownSource(e: UnknownSourceException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(body("UNKNOWN_SOURCE", e.message ?: "unknown source type"))

    /**
     * The controller's own `requireNotNull` guards (missing verified JWT
     * context) + the service's `require(...)` validations both surface as
     * [IllegalArgumentException] — but only the "Missing authenticated …"
     * ones are an auth failure (401); the rest are client-data problems
     * (400: a bad UUID, a foreign client file, a source that's not
     * connected).
     */
    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(e: IllegalArgumentException): ResponseEntity<Map<String, String>> {
        val message = e.message ?: "bad request"
        return if (message.startsWith("Missing authenticated")) {
            ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body("UNAUTHENTICATED", message))
        } else {
            ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body("BAD_REQUEST", message))
        }
    }

    @ExceptionHandler(IllegalStateException::class)
    fun stateError(e: IllegalStateException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(body("STATE_CONFLICT", e.message ?: "state conflict"))

    @ExceptionHandler(MaxUploadSizeExceededException::class)
    fun uploadTooLarge(e: MaxUploadSizeExceededException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
            .body(body("UPLOAD_TOO_LARGE", "the archive exceeds the import size limit"))

    @ExceptionHandler(StorageException::class)
    fun storageUnavailable(e: StorageException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .body(body("STORAGE_UNAVAILABLE", e.message ?: "object storage is not configured or unreachable"))

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<Map<String, String>> {
        log.error("connector-facade: unhandled exception", e)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(body("INTERNAL", "The connector service could not complete the request. Try again or contact your administrator."))
    }
}
