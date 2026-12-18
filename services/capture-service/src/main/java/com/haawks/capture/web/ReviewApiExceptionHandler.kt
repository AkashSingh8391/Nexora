package com.haawks.capture.web

import com.haawks.capture.filing.FilingSourceException
import com.haawks.capture.review.InvalidClientAssignmentException
import com.haawks.capture.review.QueueItemNotFoundException
import com.haawks.capture.review.UnauthorizedReviewerException
import com.haawks.capture.storage.DocumentTooLargeException
import com.haawks.capture.store.DocumentUnavailableException
import com.haawks.capture.store.InvalidReviewStateException
import com.haawks.capture.store.UnknownDocumentException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/**
 * Maps the facade's domain exceptions onto honest HTTP codes so staff UIs
 * get 4xx (their fault / not permitted), never a bare 500 for a domain
 * rejection:
 *
 *  - missing verified JWT context        → 401 (no authenticated tenant/firm)
 *  - queue item not found in the firm    → 404
 *  - reviewer lacks the capability        → 403
 *  - invalid / cross-firm client assign.  → 400
 *  - unknown correction field / bad body  → 400
 *  - illegal review/filing state          → 409 (decision is final / not fileable)
 *
 * Uncaught exceptions still surface as 500 (a real fault, logged).
 */
@RestControllerAdvice
class ReviewApiExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    private fun body(code: String, message: String) = mapOf("error" to code, "message" to message)

    @ExceptionHandler(QueueItemNotFoundException::class)
    fun notFound(e: QueueItemNotFoundException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(body("NOT_FOUND", e.message ?: "review-queue item not found"))

    /** The preview source document is gone from the (tenant, firm) scope. */
    @ExceptionHandler(UnknownDocumentException::class)
    fun unknownDocument(e: UnknownDocumentException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(body("NOT_FOUND", e.message ?: "document not found"))

    /** The source object is absent from storage (or storage unconfigured). */
    @ExceptionHandler(DocumentUnavailableException::class)
    fun previewUnavailable(e: DocumentUnavailableException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(body("SOURCE_UNAVAILABLE", e.message ?: "preview source unavailable"))

    /** The object exceeds the storage's size cap — never streams it. */
    @ExceptionHandler(DocumentTooLargeException::class)
    fun previewTooLarge(e: DocumentTooLargeException): ResponseEntity<Map<String, String>> =
        // 413 by number: the Boot 4 / Spring 7 HttpStatus enum renamed the
        // 413 constant, so a literal stays portable across the framework.
        ResponseEntity.status(413)
            .body(body("PREVIEW_TOO_LARGE", "document exceeds the preview size cap"))

    @ExceptionHandler(UnauthorizedReviewerException::class)
    fun forbidden(e: UnauthorizedReviewerException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.FORBIDDEN).body(body("UNAUTHORIZED_REVIEWER", e.message ?: "capability denied"))

    @ExceptionHandler(InvalidReviewStateException::class)
    fun conflict(e: InvalidReviewStateException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(body("INVALID_REVIEW_STATE", e.message ?: "illegal review transition"))

    @ExceptionHandler(FilingSourceException::class)
    fun filingConflict(e: FilingSourceException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(body("FILING_SOURCE", e.message ?: "document not fileable"))

    @ExceptionHandler(InvalidClientAssignmentException::class)
    fun badClientAssignment(e: InvalidClientAssignmentException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body("INVALID_CLIENT_ASSIGNMENT", e.message ?: "unknown or cross-firm client"))

    /**
     * The controller's own `requireNotNull` guards (missing verified JWT
     * context) + service `require(...)` validations both surface as
     * [IllegalArgumentException] — but only the "Missing authenticated …"
     * ones are an auth failure (401); the rest are client-data problems (400).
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

    @ExceptionHandler(NoSuchElementException::class)
    fun noSuchElement(e: NoSuchElementException): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.NOT_FOUND).body(body("NOT_FOUND", e.message ?: "not found"))

    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<Map<String, String>> {
        log.error("capture-facade: unhandled exception", e)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(body("INTERNAL", e.message ?: "internal error"))
    }
}
