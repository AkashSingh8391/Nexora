package com.nexora.core.exception

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageConversionException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestControllerAdvice

/**
 * Maps core-app's domain exceptions to clean HTTP statuses with a
 * client-readable `{"error","message"}` body — the shape the web client's
 * `toError()` already parses (identity-service ships the identical contract;
 * core-app was missing it, so domain errors surfaced as a bare 500 with no
 * body).
 *
 * Placed under `com.nexora.core` so CoreApplication's component scan picks
 * it up. This is the SINGLE advice in core-app — do not add a second
 * @RestControllerAdvice, which would create conflicting resolution order.
 *
 * Handler precedence: Spring resolves the MOST SPECIFIC matching
 * [ExceptionHandler], so the concrete handlers below all outrank the final
 * catch-all `Exception` handler. Without them, that catch-all would shadow
 * the `@ResponseStatus` annotations on [AccessDeniedException] /
 * [PermissionDeniedException] / [NotFoundException] (the
 * `ExceptionHandlerExceptionResolver` runs before `@ResponseStatus`
 * resolution), quietly converting intended 403/404 into 500 — which is
 * exactly the "authorization failure masquerading as a 500" failure the
 * audit asks us to avoid.
 *
 * Note on 401/403 authorization: in core-app, unauthenticated (401) and
 * missing-permission (403) responses are written directly by
 * [com.nexora.core.api.middleware.AuthInterceptor] /
 * [com.nexora.core.api.middleware.RBACInterceptor] (no exception thrown),
 * so no `UnauthorizedException`/`AccessDeniedException` handler is needed
 * for the interceptor path. The [AccessDeniedException] handler covers the
 * service-layer throws (ClientFileService) that DO surface as exceptions.
 */
@RestControllerAdvice
class CoreExceptionHandler {

    private val log = LoggerFactory.getLogger(CoreExceptionHandler::class.java)

    // ── Authorization (service-layer throws → 403, not 500) ─────────────
    @ExceptionHandler(AccessDeniedException::class)
    fun accessDenied(ex: AccessDeniedException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(mapOf("error" to "FORBIDDEN", "message" to (ex.message ?: "Forbidden")))
    }

    @ExceptionHandler(PermissionDeniedException::class)
    fun permissionDenied(ex: PermissionDeniedException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(mapOf("error" to "FORBIDDEN", "message" to (ex.message ?: "Forbidden")))
    }

    @ExceptionHandler(ConflictException::class)
    fun conflict(ex: ConflictException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(mapOf("error" to "CONFLICT", "message" to (ex.message ?: "Conflict")))
    }

    // Oversized upload: the caller shrank the payload. Concrete handler so the
    // 413 reaches the client instead of the catch-all 500.
    @ExceptionHandler(PayloadTooLargeException::class)
    fun payloadTooLarge(ex: PayloadTooLargeException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
            .body(mapOf("error" to "PAYLOAD_TOO_LARGE", "message" to (ex.message ?: "File exceeds the maximum allowed size")))
    }

    // Multipart boundary rejection: Spring's MultipartFilter rejects a
    // body > spring.servlet.multipart.max-request-size BEFORE the controller
    // runs, throwing MaxUploadSizeExceededException. Without this handler it
    // lands on the catch-all 500. Same 413 contract as the service-layer
    // PayloadTooLargeException (per-file cap).
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException::class)
    fun multipartTooLarge(
        ex: org.springframework.web.multipart.MaxUploadSizeExceededException,
        @RequestHeader(value = "X-Correlation-Id", required = false) correlationId: String?
    ): ResponseEntity<Map<String, String>> {
        log.warn("Multipart upload rejected at the boundary (correlation=${correlationId ?: "n/a"})")
        val body = mutableMapOf(
            "error" to "PAYLOAD_TOO_LARGE",
            "message" to "Upload exceeds the maximum request size"
        )
        if (correlationId != null) body["correlationId"] = correlationId
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(body)
    }

    // Service-layer throws (ClientService.getById / lifecycle) use
    // ResponseStatusException to signal 404/403. Without this explicit
    // handler the catch-all `Exception` below would swallow it and return
    // 500 instead of the intended status. Preserving the carried status.
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException::class)
    fun responseStatus(ex: org.springframework.web.server.ResponseStatusException): ResponseEntity<Map<String, String>> {
        val code = ex.statusCode.value()
        val name = HttpStatus.resolve(code)?.name ?: "HTTP_$code"
        return ResponseEntity.status(ex.statusCode)
            .body(mapOf("error" to name, "message" to (ex.reason ?: name)))
    }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException::class)
    fun methodNotAllowed(
        ex: org.springframework.web.HttpRequestMethodNotSupportedException
    ): ResponseEntity<Map<String, String>> {
        val supportedMethods = ex.supportedHttpMethods
        val builder = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
        if (supportedMethods != null) builder.allow(*supportedMethods.toTypedArray())
        val supported = supportedMethods
            ?.joinToString(", ") { it.name() }
            ?.let { " Supported methods: $it." }
            ?: ""
        return builder.body(
            mapOf(
                "error" to "METHOD_NOT_ALLOWED",
                "message" to "HTTP method ${ex.method} is not supported for this endpoint.$supported"
            )
        )
    }

    // A malformed @PathVariable (e.g. a non-UUID on /client-files/{id}) makes
    // Spring's type converter throw before the controller runs. Spring maps
    // it to 400, but our catch-all would intercept it first — handle it here.
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException::class)
    fun typeMismatch(ex: org.springframework.web.method.annotation.MethodArgumentTypeMismatchException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(mapOf("error" to "BAD_REQUEST", "message" to "Invalid value for parameter '${ex.name}'"))
    }

    // ── Not found ────────────────────────────────────────────────────────
    @ExceptionHandler(NotFoundException::class)
    fun notFound(ex: NotFoundException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(mapOf("error" to "NOT_FOUND", "message" to (ex.message ?: "Not found")))
    }

    @ExceptionHandler(NoSuchElementException::class)
    fun noSuchElement(ex: NoSuchElementException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(mapOf("error" to "NOT_FOUND", "message" to (ex.message ?: "Not found")))
    }

    // A request path that matches no controller AND no static resource
    // (e.g. a mistyped API path, or a route that belongs to the OTHER
    // service and is mis-routed at the proxy). That is a 404, never a 500.
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException::class)
    fun unknownPath(ex: org.springframework.web.servlet.resource.NoResourceFoundException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(mapOf("error" to "NOT_FOUND", "message" to "Unknown endpoint: ${ex.resourcePath}"))
    }

    // ── Client / pre-state errors → 400 ──────────────────────────────────
    // "User already exists", "Role not found in this firm", missing
    // firm/tenant context, invalid credentials supplied by the caller.
    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(ex: IllegalArgumentException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(mapOf("error" to "BAD_REQUEST", "message" to (ex.message ?: "Bad request")))
    }

    // Bean Validation on @Valid @RequestBody (@NotBlank/@Email/@Size).
    // hibernate-validator is on the classpath; a validation failure is a
    // client error (400), never a 500.
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun invalidBody(ex: MethodArgumentNotValidException): ResponseEntity<Map<String, String>> {
        val fieldMsg = ex.bindingResult.fieldErrors
            .firstOrNull()
            ?.let { "${it.field}: ${it.defaultMessage}" }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(mapOf("error" to "BAD_REQUEST", "message" to (fieldMsg ?: "Invalid request body")))
    }

    // Malformed JSON / wrong-typed request bodies are client errors, not 500.
    @ExceptionHandler(HttpMessageConversionException::class)
    fun malformedBody(ex: HttpMessageConversionException): ResponseEntity<Map<String, String>> {
        log.warn("Malformed request body: ${ex.message}")
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(mapOf("error" to "BAD_REQUEST", "message" to "Malformed request body"))
    }

    // ── Conflicting state → 409 ──────────────────────────────────────────
    // "Member is already deactivated / not deactivated", activation races.
    @ExceptionHandler(IllegalStateException::class)
    fun conflict(ex: IllegalStateException): ResponseEntity<Map<String, String>> {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(mapOf("error" to "CONFLICT", "message" to (ex.message ?: "Conflict")))
    }

    // Transient database failures → 503 (retryable), not the catch-all 500.
    // Shared-team Postgres unreachable / pool exhausted (e.g. the "Network is
    // unreachable" window that broke share-link revoke on 2026-12-01): the
    // request is well-formed and the DB simply isn't answering. A 503 with a
    // truthful message tells the client "retry shortly" — the generic
    // "An unexpected error occurred" 500 was masking exactly this. Only the
    // TRANSIENT types map here: an unreachable pool or a slow query is
    // retryable; a constraint/grammar failure is a real bug and stays on the
    // catch-all 500. Both handlers carry the correlation id so support can
    // trace the outage window in the server log.
    private fun serviceUnavailable(
        ex: Exception,
        request: jakarta.servlet.http.HttpServletRequest?
    ): ResponseEntity<Map<String, String>> {
        val correlationId =
            request?.getAttribute(com.nexora.core.filter.CorrelationIdFilter.REQUEST_ATTR) as? String
        log.error("Database unavailable during request (correlation=${correlationId ?: "n/a"})", ex)
        val body = mutableMapOf(
            "error" to "SERVICE_UNAVAILABLE",
            "message" to "Service temporarily unavailable — the database could not be reached. Please try again in a moment."
        )
        if (correlationId != null) body["correlationId"] = correlationId
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(com.nexora.core.filter.CorrelationIdFilter.HEADER, correlationId ?: "")
            .body(body)
    }

    // JdbcTemplate/NamedJdbcTemplate couldn't get a connection (pool dry or
    // network unreachable): the exact exception in the 2026-12-01 log.
    @ExceptionHandler(org.springframework.jdbc.CannotGetJdbcConnectionException::class)
    fun cannotGetConnection(
        ex: org.springframework.jdbc.CannotGetJdbcConnectionException,
        request: jakarta.servlet.http.HttpServletRequest?
    ): ResponseEntity<Map<String, String>> = serviceUnavailable(ex, request)

    // The transaction couldn't even open (Hibernate's JpaTransactionManager
    // wraps the connection failure here when the EntityManager kicks in).
    @ExceptionHandler(org.springframework.transaction.CannotCreateTransactionException::class)
    fun cannotStartTransaction(
        ex: org.springframework.transaction.CannotCreateTransactionException,
        request: jakarta.servlet.http.HttpServletRequest?
    ): ResponseEntity<Map<String, String>> = serviceUnavailable(ex, request)

    // A single query outlived its timeout — retryable, not "unexpected".
    @ExceptionHandler(org.springframework.dao.QueryTimeoutException::class)
    fun queryTimeout(
        ex: org.springframework.dao.QueryTimeoutException,
        request: jakarta.servlet.http.HttpServletRequest?
    ): ResponseEntity<Map<String, String>> = serviceUnavailable(ex, request)

    // Object storage unreachable / unconfigured / object missing: a preview or
    // download that can't reach the backend store is a 502 (bad gateway to the
    // storage service), not the catch-all 500. No storage detail is leaked —
    // the client just sees the generic "storage unavailable" contract.
    @ExceptionHandler(com.nexora.core.storage.StorageException::class)
    fun storageUnavailable(
        ex: com.nexora.core.storage.StorageException,
        request: jakarta.servlet.http.HttpServletRequest?
    ): ResponseEntity<Map<String, String>> {
        log.error("Object storage error during request (correlation=${
            (request?.getAttribute(com.nexora.core.filter.CorrelationIdFilter.REQUEST_ATTR) as? String) ?: "n/a"
        })", ex)
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
            .body(
                mapOf(
                    "error" to "STORAGE_UNAVAILABLE",
                    "message" to "Document storage is unavailable — the file could not be retrieved. Please try again."
                )
            )
    }

    // ── Catch-all: last resort only ─────────────────────────────────────
    // Anything not matched above (unexpected runtime failures). No stack
    // trace or DB detail is ever returned to the client. The correlation id
    // (CorrelationIdFilter request attribute) IS returned — it is the only
    // thing that lets support match a failed UI action to a server log line
    // (§15.2 error states: "500 shows the correlation ref").
    @ExceptionHandler(Exception::class)
    fun unexpected(
        ex: Exception,
        request: jakarta.servlet.http.HttpServletRequest?
    ): ResponseEntity<Map<String, String>> {
        val correlationId =
            request?.getAttribute(com.nexora.core.filter.CorrelationIdFilter.REQUEST_ATTR) as? String
        log.error("Unhandled exception during request (correlation=${correlationId ?: "n/a"})", ex)
        val body = mutableMapOf(
            "error" to "INTERNAL",
            "message" to "An unexpected error occurred"
        )
        if (correlationId != null) body["correlationId"] = correlationId
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .header(com.nexora.core.filter.CorrelationIdFilter.HEADER, correlationId ?: "")
            .body(body)
    }
}
